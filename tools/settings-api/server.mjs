import http from "node:http";
import { SettingsApiEngine } from "./engine.mjs";
import { RequestQueue } from "./queue.mjs";
import { askAssistant } from "./harness.mjs";

function readJsonBody(req, maxBytes = 256 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on("data", (chunk) => {
      total += chunk.length;
      if (total > maxBytes) {
        const err = new Error("Payload too large");
        err.statusCode = 413;
        reject(err);
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      if (chunks.length === 0) return resolve({});
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString("utf8")));
      } catch {
        const err = new Error("Invalid JSON body");
        err.statusCode = 400;
        reject(err);
      }
    });
    req.on("error", reject);
  });
}

function sendJson(res, status, data, extraHeaders = {}) {
  const body = JSON.stringify(data);
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "content-length": Buffer.byteLength(body),
    ...extraHeaders
  });
  res.end(body);
}

export function createSettingsApiServer({
  engine = new SettingsApiEngine(),
  queue = new RequestQueue({ maxConcurrentReads: 16, maxQueueSize: 64, requestTimeoutMs: 5000 }),
  llmClient = null
} = {}) {
  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || "/", "http://127.0.0.1");

    try {
      if (req.method === "GET" && url.pathname === "/health") {
        return sendJson(res, 200, {
          ok: true,
          revision: engine.revision,
          queue: queue.getMetrics()
        });
      }

      if (req.method !== "POST") {
        return sendJson(res, 405, { error: "Method not allowed" });
      }

      const body = await readJsonBody(req);

      switch (url.pathname) {
        case "/api/capabilities/search": {
          const result = await queue.enqueue("read", () =>
            engine.searchCapabilities(body.query ?? "", body.limit ?? 12)
          );
          return sendJson(res, 200, result);
        }
        case "/api/settings/describe": {
          const result = await queue.enqueue("read", () => engine.describe(body.ids ?? []));
          return sendJson(res, 200, result);
        }
        case "/api/settings/read": {
          const result = await queue.enqueue("read", () =>
            engine.read(body.ids ?? [], body.scope ?? null, body.context ?? {})
          );
          return sendJson(res, 200, result);
        }
        case "/api/settings/explain": {
          const result = await queue.enqueue("read", () =>
            engine.explainEffective(body.ids ?? [], body.context ?? {})
          );
          return sendJson(res, 200, result);
        }
        case "/api/settings/plan": {
          const result = await queue.enqueue("read", () =>
            engine.planPatch(
              body.changes ?? {},
              body.expectedRevision ?? engine.revision,
              body.context ?? {}
            )
          );
          return sendJson(res, result.isValid ? 200 : 400, result);
        }
        case "/api/settings/apply": {
          const result = await queue.enqueue("write", () => engine.applyPlan(body.planId));
          return sendJson(res, result.applied ? 200 : 409, result);
        }
        case "/api/settings/rollback": {
          const result = await queue.enqueue("write", () => engine.rollback(body.undoToken));
          return sendJson(res, result.restored ? 200 : 409, result);
        }
        case "/api/ask": {
          const result = await queue.enqueue("read", () =>
            askAssistant({
              question: body.question ?? "",
              context: body.context ?? {},
              engine,
              llmClient,
              proposeChanges: Boolean(body.proposeChanges)
            })
          );
          return sendJson(res, 200, result);
        }
        default:
          return sendJson(res, 404, { error: `Unknown route ${url.pathname}` });
      }
    } catch (err) {
      const status = err.statusCode || 500;
      const headers = err.retryAfterSec ? { "retry-after": String(err.retryAfterSec) } : {};
      return sendJson(res, status, { error: err.message || "Internal server error" }, headers);
    }
  });

  return { server, engine, queue };
}

// CLI entrypoint: node server.mjs --port 4390
if (import.meta.url === `file://${process.argv[1]}`) {
  const portIdx = process.argv.indexOf("--port");
  const port = portIdx >= 0 ? Number(process.argv[portIdx + 1]) : 4390;
  const { server } = createSettingsApiServer();
  server.listen(port, "127.0.0.1", () => {
    console.log(`Plektra Settings API listening at http://127.0.0.1:${port}`);
  });
}
