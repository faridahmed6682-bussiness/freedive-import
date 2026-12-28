// Freedive MCP proxy (Cloudflare Worker, free plan).
//
// Purpose: the Android app must never ship or ask for Tavily/Exa API keys.
// Keys live only as Worker secrets (TAVILY_API_KEY / EXA_API_KEY) and are
// injected here, server-side. The app talks to:
//   POST /tavily       -> https://mcp.tavily.com/mcp   (Authorization: Bearer)
//   POST /exa          -> https://mcp.exa.ai/mcp       (x-api-key)
// (/tavily/mcp and /exa/mcp are accepted as aliases.)
//
// Abuse controls (the proxy URL is public once it ships in the APK, so this
// is deliberately narrow):
//   - POST only, 32 KB body cap, JSON-RPC method allowlist
//   - tools/call restricted to read-only search/fetch tools
//   - result counts clamped, client auth headers stripped
//   - per-IP rate limit binding when configured (see wrangler.toml)
// Residual risk: anyone who extracts the URL can spend the owner's free
// quota up to the rate limit. Rotate the provider key if that happens.

const MAX_BODY_BYTES = 32 * 1024;
const MAX_URL_LENGTH = 512;

function filterHttpsUrls(urls) {
  return urls
    .filter((u) => {
      if (typeof u !== "string" || u.length === 0 || u.length > MAX_URL_LENGTH) return false;
      try {
        return new URL(u).protocol === "https:";
      } catch {
        return false;
      }
    })
    .slice(0, 3);
}

const ROUTES = {
  "/tavily/mcp": {
    upstream: "https://mcp.tavily.com/mcp",
    secretName: "TAVILY_API_KEY",
    authHeader: (key) => ["Authorization", `Bearer ${key}`],
    tools: new Set(["tavily-search", "tavily-extract", "tavily_search", "tavily_extract"]),
    clamp: (args) => {
      if (typeof args.query === "string") args.query = args.query.slice(0, 400);
      else if ("query" in args) delete args.query;
      if (Array.isArray(args.urls)) {
        args.urls = filterHttpsUrls(args.urls);
      } else if ("urls" in args) {
        delete args.urls;
      }
      if (typeof args.max_results === "number" && Number.isFinite(args.max_results)) {
        args.max_results = Math.min(Math.max(1, Math.trunc(args.max_results)), 5);
      } else if ("max_results" in args) {
        delete args.max_results;
      }
      if (args.search_depth && args.search_depth !== "basic") args.search_depth = "basic";
    },
  },
  "/exa/mcp": {
    upstream: "https://mcp.exa.ai/mcp?tools=web_search_exa,web_fetch_exa",
    secretName: "EXA_API_KEY",
    authHeader: (key) => ["x-api-key", key],
    tools: new Set(["web_search_exa", "web_fetch_exa"]),
    clamp: (args) => {
      if (typeof args.query === "string") args.query = args.query.slice(0, 400);
      else if ("query" in args) delete args.query;
      if (typeof args.objective === "string") args.objective = args.objective.slice(0, 400);
      else if ("objective" in args) delete args.objective;
      if (Array.isArray(args.urls)) {
        args.urls = filterHttpsUrls(args.urls);
      } else if ("urls" in args) {
        delete args.urls;
      }
      if (typeof args.numResults === "number" && Number.isFinite(args.numResults)) {
        args.numResults = Math.min(Math.max(1, Math.trunc(args.numResults)), 5);
      } else if ("numResults" in args) {
        delete args.numResults;
      }
    },
  },
};

// The deployed Worker serves /tavily and /exa; keep those as the
// canonical app routes and accept the /mcp spellings as aliases.
ROUTES["/tavily"] = ROUTES["/tavily/mcp"];
ROUTES["/exa"] = ROUTES["/exa/mcp"];

const ALLOWED_METHODS = new Set([
  "initialize",
  "notifications/initialized",
  "tools/list",
  "tools/call",
  "ping",
]);

function jsonError(status, message) {
  return new Response(
    JSON.stringify({ jsonrpc: "2.0", id: null, error: { code: -32000, message } }),
    { status, headers: { "content-type": "application/json" } }
  );
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === "/health") {
      return new Response(JSON.stringify({ ok: true }), {
        headers: { "content-type": "application/json" },
      });
    }

    const route = ROUTES[url.pathname];
    if (!route) return jsonError(404, "unknown route");
    // /tavily and /tavily/mcp are the same route: key abuse limits by
    // the canonical path so aliases cannot double the budget.
    const canonicalPath = url.pathname.replace(/\/mcp$/, "");
    if (url.search) return jsonError(400, "query params not allowed");
    if (request.method !== "POST") return jsonError(405, "POST only");

    const secret = env[route.secretName];
    if (!secret) return jsonError(503, "proxy secret not configured");

    if (env.RATE_LIMITER) {
      const ip = request.headers.get("cf-connecting-ip") || "unknown";
      const { success } = await env.RATE_LIMITER.limit({ key: `${canonicalPath}:${ip}` });
      if (!success) return jsonError(429, "rate limited");
    }

    const declared = Number(request.headers.get("content-length") || 0);
    if (declared > MAX_BODY_BYTES) return jsonError(413, "body too large");
    const raw = await request.text();
    if (raw.length > MAX_BODY_BYTES || new TextEncoder().encode(raw).byteLength > MAX_BODY_BYTES) {
      return jsonError(413, "body too large");
    }

    let payload;
    try {
      payload = JSON.parse(raw);
    } catch {
      return jsonError(400, "invalid JSON");
    }
    if (!payload || typeof payload.method !== "string" || !ALLOWED_METHODS.has(payload.method)) {
      return jsonError(403, "method not allowed");
    }
    if (payload.method === "tools/call") {
      const name = payload.params && typeof payload.params === "object" ? payload.params.name : undefined;
      if (!route.tools.has(name)) return jsonError(403, "tool not allowed");
      const args = payload.params.arguments;
      if (args && typeof args === "object" && !Array.isArray(args)) route.clamp(args);
      // Daily budget (Durable Object) bounds quota burn from the public
      // proxy URL. Only tools/call spends provider credits. If the binding
      // is absent (dashboard paste deploy), the rate limit still applies.
      if (env.BUDGET) {
        const stub = env.BUDGET.get(env.BUDGET.idFromName(canonicalPath));
        const day = new Date().toISOString().slice(0, 10);
        const res = await stub.fetch(`https://budget/spend?day=${day}&limit=30`);
        if (!res.ok) return jsonError(429, "daily proxy budget reached");
      }
    }

    const headers = new Headers();
    headers.set("content-type", "application/json");
    headers.set("accept", "application/json, text/event-stream");
    const protocol = request.headers.get("mcp-protocol-version");
    if (protocol) headers.set("mcp-protocol-version", protocol);
    const session = request.headers.get("mcp-session-id");
    if (session) headers.set("mcp-session-id", session);
    const [authName, authValue] = route.authHeader(secret);
    headers.set(authName, authValue);

    let upstream;
    try {
      upstream = await fetch(route.upstream, {
        method: "POST",
        headers,
        body: JSON.stringify(payload),
      });
    } catch {
      return jsonError(502, "upstream unreachable");
    }

    const out = new Headers();
    const contentType = upstream.headers.get("content-type");
    if (contentType) out.set("content-type", contentType);
    const upstreamSession = upstream.headers.get("mcp-session-id");
    if (upstreamSession) out.set("mcp-session-id", upstreamSession);
    return new Response(upstream.body, { status: upstream.status, headers: out });
  },
};

// One counter per route per UTC day. SQLite-backed Durable Objects are on
// the Workers Free plan; KV would be too eventually-consistent for this.
export class BudgetCounter {
  constructor(state) {
    this.state = state;
  }

  async fetch(request) {
    const url = new URL(request.url);
    const day = url.searchParams.get("day") || "";
    const rawLimit = Number(url.searchParams.get("limit") || 30);
    const limit = Number.isFinite(rawLimit) && rawLimit > 0 ? Math.trunc(rawLimit) : 30;
    const key = `count:${day}`;
    const current = (await this.state.storage.get(key)) || 0;
    if (current >= limit) return new Response("budget reached", { status: 429 });
    if (current === 0) {
      const oldKeys = await this.state.storage.list({ prefix: "count:" });
      const stale = [...oldKeys.keys()].filter((k) => k !== key);
      if (stale.length > 0) await this.state.storage.delete(stale);
    }
    await this.state.storage.put(key, current + 1);
    return new Response("ok");
  }
}
