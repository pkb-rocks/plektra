import crypto from "node:crypto";
import { SETTINGS_SPECS, CAPABILITY_RECIPES } from "./catalog.mjs";

const BLOCKED_KEY_PATTERNS = [/secret/i, /api[_-]?key/i, /token/i, /password/i, /clipboard/i, /editor[_-]?text/i];

function coerceValue(spec, raw) {
  switch (spec.type) {
    case "boolean":
      if (typeof raw === "boolean") return raw;
      if (raw === "true") return true;
      if (raw === "false") return false;
      return undefined;
    case "int":
    case "long":
      if (typeof raw === "number" && Number.isInteger(raw)) return raw;
      if (typeof raw === "string" && /^-?\d+$/.test(raw)) return Number.parseInt(raw, 10);
      return undefined;
    case "float":
      if (typeof raw === "number" && Number.isFinite(raw)) return raw;
      if (typeof raw === "string" && raw.trim() !== "" && Number.isFinite(Number(raw))) return Number(raw);
      return undefined;
    case "string":
      return typeof raw === "string" ? raw : undefined;
    case "string_set":
      if (Array.isArray(raw) && raw.every((x) => typeof x === "string")) {
        return [...new Set(raw)];
      }
      return undefined;
    default:
      return undefined;
  }
}

function scoreTokens(tokens, haystack, titleLower) {
  if (tokens.length === 0) return 1;
  let score = 0;
  for (const t of tokens) {
    if (titleLower.includes(t)) score += 3;
    else if (haystack.includes(t)) score += 1;
  }
  return score;
}

export class SettingsApiEngine {
  constructor(initialValues = {}) {
    this.specs = SETTINGS_SPECS;
    this.recipes = CAPABILITY_RECIPES;
    this.byId = new Map(this.specs.map((s) => [s.id, s]));
    this.byStorageKey = new Map(this.specs.map((s) => [s.storageKey, s]));
    this.store = new Map();
    this.revision = 1;
    this.pendingPlans = new Map();
    this.undoTokens = new Map();

    for (const [k, v] of Object.entries(initialValues)) {
      const spec = this.findSpec(k);
      if (spec) {
        const coerced = coerceValue(spec, v);
        if (coerced !== undefined) this.store.set(spec.storageKey, coerced);
      }
    }
  }

  findSpec(idOrKey) {
    return this.byId.get(idOrKey) ?? this.byStorageKey.get(idOrKey) ?? null;
  }

  getValue(spec, context = {}) {
    if (this.store.has(spec.storageKey)) {
      return this.store.get(spec.storageKey);
    }
    return spec.defaultByContext ? spec.defaultByContext(context) : spec.defaultValue;
  }

  toDescriptor(spec) {
    return {
      id: spec.id,
      storageKey: spec.storageKey,
      domain: spec.domain,
      type: spec.type,
      defaultValue: spec.defaultValue,
      allowedValues: spec.allowedValues ?? null,
      range: spec.range ?? null,
      syncScope: spec.syncScope,
      backupPolicy: spec.backupPolicy,
      directBoot: spec.directBoot,
      writeAccess: spec.writeAccess,
      deepLinkId: spec.deepLinkId ?? null,
      title: spec.title,
      summary: spec.summary,
      sideEffects: spec.sideEffects ?? []
    };
  }

  searchCapabilities(query = "", limit = 12) {
    const tokens = String(query).toLowerCase().split(/\s+/).filter(Boolean);
    const settings = this.specs
      .map((spec) => {
        const hay = `${spec.id} ${spec.storageKey} ${spec.title} ${spec.summary} ${spec.domain} ${(spec.keywords || []).join(" ")}`.toLowerCase();
        const score = scoreTokens(tokens, hay, spec.title.toLowerCase());
        return score > 0 ? { score, descriptor: this.toDescriptor(spec) } : null;
      })
      .filter(Boolean)
      .sort((a, b) => b.score - a.score)
      .slice(0, limit)
      .map((x) => x.descriptor);

    const recipes = this.recipes
      .map((recipe) => {
        const hay = `${recipe.id} ${recipe.title} ${recipe.summary} ${(recipe.keywords || []).join(" ")}`.toLowerCase();
        const score = scoreTokens(tokens, hay, recipe.title.toLowerCase());
        return score > 0 ? { score, recipe } : null;
      })
      .filter(Boolean)
      .sort((a, b) => b.score - a.score)
      .slice(0, 6)
      .map((x) => x.recipe);

    return { query, revision: this.revision, settings, recipes };
  }

  describe(ids = []) {
    const list = ids.length ? ids.map((id) => this.findSpec(id)).filter(Boolean) : this.specs;
    return { revision: this.revision, settings: list.map((s) => this.toDescriptor(s)) };
  }

  read(ids = [], scope = null, context = {}) {
    const list = ids.length ? ids.map((id) => this.findSpec(id)).filter(Boolean) : this.specs;
    const values = {};
    for (const spec of list) {
      if (scope && spec.syncScope !== scope) continue;
      values[spec.id] = this.getValue(spec, context);
    }
    return { revision: this.revision, values };
  }

  explainEffective(ids = [], context = {}) {
    const list = ids.length ? ids.map((id) => this.findSpec(id)).filter(Boolean) : this.specs;
    const mergedContext = {
      ...context,
      isHardwareOnlyMode: context.isHardwareOnlyMode ?? Boolean(this.getValue(this.findSpec("bar.hardware_only_mode"), context))
    };
    const resolutions = {};
    for (const spec of list) {
      const storedValue = this.getValue(spec, mergedContext);
      const eff = spec.effectivenessRule
        ? spec.effectivenessRule(storedValue, mergedContext)
        : { effectiveValue: storedValue, isEffective: true, reason: null };
      resolutions[spec.id] = {
        settingId: spec.id,
        storedValue,
        effectiveValue: eff.effectiveValue,
        isEffective: eff.isEffective,
        reason: eff.reason
      };
    }
    return { revision: this.revision, resolutions };
  }

  planPatch(changes = {}, expectedRevision = this.revision, context = {}) {
    const errors = [];
    const warnings = [];
    const planned = [];

    if (expectedRevision !== this.revision) {
      errors.push(`Revision mismatch: expected ${expectedRevision}, current is ${this.revision}`);
    }

    const seenStorageKeys = new Set();

    for (const [idOrKey, rawVal] of Object.entries(changes)) {
      if (BLOCKED_KEY_PATTERNS.some((re) => re.test(idOrKey))) {
        errors.push(`Access denied for sensitive key '${idOrKey}'`);
        continue;
      }
      const spec = this.findSpec(idOrKey);
      if (!spec) {
        errors.push(`Unknown setting '${idOrKey}'`);
        continue;
      }
      if (seenStorageKeys.has(spec.storageKey)) {
        errors.push(`Duplicate setting target for storage key '${spec.storageKey}' (via '${idOrKey}')`);
        continue;
      }
      seenStorageKeys.add(spec.storageKey);
      if (spec.writeAccess === "user_only") {
        errors.push(`Setting '${spec.id}' is user-only`);
        continue;
      }
      if (spec.writeAccess === "firmware_planned") {
        errors.push(`Setting '${spec.id}' requires a dedicated firmware write plan`);
        continue;
      }
      const typed = coerceValue(spec, rawVal);
      if (typed === undefined) {
        errors.push(`Invalid type for '${spec.id}': expected ${spec.type}`);
        continue;
      }
      if (spec.allowedValues && !spec.allowedValues.includes(typed)) {
        errors.push(`Value '${typed}' not in allowedValues [${spec.allowedValues.join(", ")}] for '${spec.id}'`);
        continue;
      }
      if (spec.validate && !spec.validate(typed)) {
        errors.push(`Value '${typed}' failed validation for '${spec.id}'`);
        continue;
      }
      if (spec.range && (typed < spec.range.min || typed > spec.range.max)) {
        errors.push(`Value ${typed} out of range [${spec.range.min}, ${spec.range.max}] for '${spec.id}'`);
        continue;
      }

      const before = this.getValue(spec, context);
      const effectiveAfter = spec.effectivenessRule
        ? spec.effectivenessRule(typed, context)
        : { effectiveValue: typed, isEffective: true, reason: null };
      if (!effectiveAfter.isEffective && effectiveAfter.reason) {
        warnings.push(`${spec.id}: ${effectiveAfter.reason}`);
      }
      planned.push({
        settingId: spec.id,
        storageKey: spec.storageKey,
        before,
        after: typed,
        deepLinkId: spec.deepLinkId ?? null,
        effectiveAfter,
        sideEffects: spec.sideEffects ?? []
      });
    }

    const plan = {
      planId: crypto.randomUUID(),
      expectedRevision,
      isValid: errors.length === 0,
      changes: planned,
      errors,
      warnings,
      createdAt: Date.now()
    };

    if (plan.isValid) {
      this.pendingPlans.set(plan.planId, plan);
    }
    return plan;
  }

  applyPlan(planId) {
    const plan = this.pendingPlans.get(planId);
    if (!plan) {
      return { applied: false, reason: `Unknown or already-applied plan '${planId}'`, revision: this.revision };
    }
    this.pendingPlans.delete(planId);
    if (!plan.isValid) {
      return { applied: false, reason: `Plan is invalid: ${plan.errors.join("; ")}`, revision: this.revision };
    }
    if (plan.expectedRevision !== this.revision) {
      return {
        applied: false,
        reason: `Stale plan: expected revision ${plan.expectedRevision}, current is ${this.revision}`,
        revision: this.revision
      };
    }

    const previousValues = {};
    for (const ch of plan.changes) {
      previousValues[ch.storageKey] = this.store.has(ch.storageKey) ? this.store.get(ch.storageKey) : undefined;
      this.store.set(ch.storageKey, ch.after);
    }
    this.revision += 1;
    const undoToken = crypto.randomUUID();
    this.undoTokens.set(undoToken, { previousValues, appliedRevision: this.revision });
    return {
      applied: true,
      revision: this.revision,
      appliedIds: plan.changes.map((c) => c.settingId),
      undoToken
    };
  }

  rollback(undoToken) {
    const entry = this.undoTokens.get(undoToken);
    if (!entry) {
      return { restored: false, reason: `Unknown or already-used undo token '${undoToken}'`, revision: this.revision };
    }
    if (entry.appliedRevision !== this.revision) {
      return {
        restored: false,
        reason: `Stale rollback token: applied at revision ${entry.appliedRevision}, current revision is ${this.revision}`,
        revision: this.revision
      };
    }
    this.undoTokens.delete(undoToken);
    for (const [k, prev] of Object.entries(entry.previousValues)) {
      if (prev === undefined) this.store.delete(k);
      else this.store.set(k, prev);
    }
    this.revision += 1;
    return {
      restored: true,
      revision: this.revision,
      restoredKeys: Object.keys(entry.previousValues)
    };
  }
}
