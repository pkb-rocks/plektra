import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createSettingsApiServer } from "../server.mjs";
import { RequestQueue } from "../queue.mjs";
import { SETTINGS_SPECS } from "../catalog.mjs";

async function startEphemeral(opts = {}) {
  const ctx = createSettingsApiServer(opts);
  await new Promise((resolve) => ctx.server.listen(0, "127.0.0.1", resolve));
  const { port } = ctx.server.address();
  const baseUrl = `http://127.0.0.1:${port}`;
  return { ...ctx, baseUrl };
}

async function post(baseUrl, path, body = {}) {
  const res = await fetch(`${baseUrl}${path}`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body)
  });
  return { status: res.status, json: await res.json() };
}

test("6-method Settings API lifecycle: search, describe, explain, plan, apply, rollback & secret guard", async () => {
  const { server, baseUrl } = await startEphemeral();
  try {
    const search = await post(baseUrl, "/api/capabilities/search", { query: "hardware forward delete" });
    assert.equal(search.status, 200);
    assert.ok(search.json.settings.some((s) => s.id === "modifiers.shift_backspace_delete"));
    assert.ok(search.json.recipes.some((r) => r.id === "recipe.hardware_power_typing"));

    const explain = await post(baseUrl, "/api/settings/explain", {
      ids: ["suggestions.enabled"],
      context: { isPasswordOrRestrictedField: true }
    });
    assert.equal(explain.status, 200);
    assert.equal(explain.json.resolutions["suggestions.enabled"].storedValue, true);
    assert.equal(explain.json.resolutions["suggestions.enabled"].effectiveValue, false);
    assert.equal(explain.json.resolutions["suggestions.enabled"].isEffective, false);

    // Reject secret keys
    const bad = await post(baseUrl, "/api/settings/plan", {
      changes: { "speech.secret_api_key": "sk-test" }
    });
    assert.equal(bad.status, 400);
    assert.equal(bad.json.isValid, false);

    // Valid plan -> apply -> rollback
    const plan = await post(baseUrl, "/api/settings/plan", {
      changes: { "bar.hardware_only_mode": true, "bar.text_scale": 1.2 },
      expectedRevision: 1
    });
    assert.equal(plan.status, 200);
    assert.equal(plan.json.isValid, true);

    const applied = await post(baseUrl, "/api/settings/apply", { planId: plan.json.planId });
    assert.equal(applied.status, 200);
    assert.equal(applied.json.applied, true);
    assert.equal(applied.json.revision, 2);

    const rolled = await post(baseUrl, "/api/settings/rollback", { undoToken: applied.json.undoToken });
    assert.equal(rolled.status, 200);
    assert.equal(rolled.json.restored, true);
    assert.equal(rolled.json.revision, 3);

    const readAfter = await post(baseUrl, "/api/settings/read", { ids: ["bar.hardware_only_mode"] });
    assert.equal(readAfter.json.values["bar.hardware_only_mode"], false);

    // Reject duplicate alias keys in a single plan
    const dupPlan = await post(baseUrl, "/api/settings/plan", {
      changes: { "bar.text_scale": 1.1, keyboard_bar_text_scale: 1.2 },
      expectedRevision: 3
    });
    assert.equal(dupPlan.status, 400);
    assert.equal(dupPlan.json.isValid, false);

    // Reject stale rollback after a newer write
    const p1 = await post(baseUrl, "/api/settings/plan", { changes: { "bar.text_scale": 1.1 }, expectedRevision: 3 });
    const a1 = await post(baseUrl, "/api/settings/apply", { planId: p1.json.planId });
    const p2 = await post(baseUrl, "/api/settings/plan", { changes: { "bar.text_scale": 1.3 }, expectedRevision: a1.json.revision });
    const a2 = await post(baseUrl, "/api/settings/apply", { planId: p2.json.planId });
    assert.equal(a2.status, 200);
    const staleRb = await post(baseUrl, "/api/settings/rollback", { undoToken: a1.json.undoToken });
    assert.equal(staleRb.status, 409);
    assert.equal(staleRb.json.restored, false);
  } finally {
    server.close();
  }
});

test("Concurrency stress test: >=20 simultaneous requests (reads, asks, and competing writes)", async () => {
  const { server, baseUrl } = await startEphemeral({
    llmClient: async ({ question, recipes }) => {
      // Simulate realistic 25ms async LLM latency so >=10 requests overlap in-flight
      await new Promise((r) => setTimeout(r, 25));
      return {
        answer: `Handled: ${question}`,
        proposedChanges: recipes[0]?.recommendedChanges ?? null
      };
    }
  });
  try {
    // 1. Fire 16 simultaneous read/ask/search/explain requests
    const readBurst = Array.from({ length: 16 }, (_, i) => {
      if (i % 4 === 0) return post(baseUrl, "/api/ask", { question: "hardware only minimal", proposeChanges: true });
      if (i % 4 === 1) return post(baseUrl, "/api/capabilities/search", { query: "slim variations" });
      if (i % 4 === 2) return post(baseUrl, "/api/settings/explain", { ids: ["suggestions.enabled"] });
      return post(baseUrl, "/api/settings/describe", { ids: ["bar.text_scale"] });
    });
    const readResults = await Promise.all(readBurst);
    assert.ok(readResults.every((r) => r.status === 200));

    // 2. Fire 8 competing patch plans at revision 1 simultaneously, then apply all 8 simultaneously
    const plans = await Promise.all(
      Array.from({ length: 8 }, (_, i) =>
        post(baseUrl, "/api/settings/plan", {
          changes: { "bar.text_scale": Number((0.8 + i * 0.05).toFixed(2)) },
          expectedRevision: 1
        })
      )
    );
    assert.ok(plans.every((p) => p.status === 200 && p.json.isValid));

    const applies = await Promise.all(
      plans.map((p) => post(baseUrl, "/api/settings/apply", { planId: p.json.planId }))
    );
    const winners = applies.filter((a) => a.status === 200 && a.json.applied);
    const conflicts = applies.filter((a) => a.status === 409 && !a.json.applied);

    // Exactly ONE competing write at revision 1 must win; the other 7 must fail cleanly with 409 stale revision!
    assert.equal(winners.length, 1);
    assert.equal(conflicts.length, 7);

    const healthRes = await fetch(`${baseUrl}/health`);
    const health = await healthRes.json();
    assert.equal(health.ok, true);
    assert.equal(health.revision, 2);
    assert.ok(health.queue.completed >= 32);
    assert.ok(health.queue.peakConcurrentReads >= 4);
  } finally {
    server.close();
  }
});

test("Queue backpressure returns 503 when maxQueueSize is exceeded", async () => {
  const queue = new RequestQueue({ maxConcurrentReads: 1, maxQueueSize: 2, requestTimeoutMs: 2000 });
  const { server, baseUrl } = await startEphemeral({
    queue,
    llmClient: async () => {
      await new Promise((r) => setTimeout(r, 80));
      return { answer: "slow" };
    }
  });
  try {
    const burst = await Promise.all(
      Array.from({ length: 6 }, () => post(baseUrl, "/api/ask", { question: "slim" }))
    );
    assert.ok(burst.some((r) => r.status === 503));
    assert.ok(burst.some((r) => r.status === 200));
  } finally {
    server.close();
  }
});

test("Correction defaults and E-Ink detection follow Android settings", () => {
  const specs = new Map(SETTINGS_SPECS.map(spec => [spec.id, spec]));
  for (const id of ["suggestions.compound_autocorrect", "suggestions.neural_lm_rerank"]) {
    const spec = specs.get(id);
    assert.equal(spec.defaultValue, true);
    assert.equal(spec.effectivenessRule(false, {}).effectiveValue, false);
    assert.equal(spec.effectivenessRule(true, { isPasswordOrRestrictedField: true }).effectiveValue, false);
  }
  const mode = specs.get("bar.e_ink_mode");
  assert.equal(mode.defaultValue, "auto");
  for (const isEInkDevice of [false, true]) {
    const effective = value => mode.effectivenessRule(value, { isEInkDevice }).effectiveValue;
    assert.equal(effective("auto"), isEInkDevice ? "on" : "off");
    assert.equal(effective("on"), "on");
    assert.equal(effective("off"), "off");
  }
});

test("Catalog parity: every Kotlin SettingSpec storageKey in SettingsDomains.kt exists in catalog.mjs", () => {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const ktPath = path.resolve(here, "../../../app/src/main/java/rocks/pkb/plektra/settings/SettingsDomains.kt");
  const ktSource = fs.readFileSync(ktPath, "utf8");
  const ktKeys = [...ktSource.matchAll(/storageKey\s*=\s*"([^"]+)"/g)].map((m) => m[1]);
  const jsKeys = new Set(SETTINGS_SPECS.map((s) => s.storageKey));
  assert.ok(ktKeys.length >= 20, `Expected >=20 Kotlin keys, found ${ktKeys.length}`);
  for (const key of ktKeys) {
    assert.ok(jsKeys.has(key), `Missing Kotlin storageKey '${key}' in tools/settings-api/catalog.mjs`);
  }
});

test("Catalog links match the Android targets for each linked SettingSpec", () => {
  const root = new URL("../../../app/src/main/java/rocks/pkb/plektra/", import.meta.url);
  const registry = fs.readFileSync(new URL("SettingLinks.kt", root), "utf8");
  const domains = fs.readFileSync(new URL("settings/SettingsDomains.kt", root), "utf8");
  const ids = new Map([...registry.matchAll(/const val (\w+)\s*=\s*"([^"]+)"/g)]
    .map(([, name, id]) => [name, id]));
  const targets = new Map(SETTINGS_SPECS.map(spec => [spec.id, spec.deepLinkId]));
  let checked = 0;
  for (const spec of domains.split(/\bSettingSpec\(/).slice(1)) {
    const name = spec.match(/deepLinkId\s*=\s*SettingLinkIds\.(\w+)/)?.[1];
    if (!name) continue;
    const id = spec.match(/\bid\s*=\s*"([^"]+)"/)?.[1];
    assert.ok(ids.has(name), `Missing setting link constant ${name}`);
    assert.equal(targets.get(id), ids.get(name), id);
    checked++;
  }
  assert.ok(checked >= 20);
});
