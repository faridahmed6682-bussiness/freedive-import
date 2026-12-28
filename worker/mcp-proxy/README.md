# Freedive MCP proxy (Cloudflare Worker)

Keeps Tavily/Exa API keys out of the Android app. The app has **no key
field**; keys exist only as Cloudflare Worker secrets.

## Routes

| App calls | Upstream | Secret injected |
|---|---|---|
| `POST /tavily` | `https://mcp.tavily.com/mcp` | `TAVILY_API_KEY` as `Authorization: Bearer` |
| `POST /exa` | `https://mcp.exa.ai/mcp` | `EXA_API_KEY` as `x-api-key` |
| `GET /health` | — | — |

Only read-only search/fetch tools are allowed, result counts are clamped,
bodies are capped at 32 KB, and requests are rate-limited per IP.

## One-time setup (owner, in browser — free plan, no card)

1. Sign in / sign up at https://dash.cloudflare.com (free plan).
2. Workers & Pages → Create → Worker → name it `freedive-mcp-proxy` → Deploy.
3. Edit code → paste `src/index.js` → Deploy. (Or locally:
   `cd worker/mcp-proxy && npx wrangler deploy`.)
4. Settings → Variables and Secrets → add secrets `TAVILY_API_KEY` and
   `EXA_API_KEY` with the provider keys. Type the values there yourself;
   never paste them in chat or commit them.
5. Copy the Worker URL (looks like
   `https://freedive-mcp-proxy.<account>.workers.dev`) and set
   `MCP_PROXY_BASE_URL` in
   `app/src/main/kotlin/dev/freedive/RemoteMcpClient.kt`, then rebuild.
   The URL is not a secret; the keys never leave Cloudflare.

Setup is done: the Worker is deployed and `MCP_PROXY_BASE_URL` points
at it, so Tavily connects through `/tavily` with no key field. Exa
still works keyless directly from the app; the `/exa` route is live
for key-based quota if the app is pointed at it later.

## Abuse note

The proxy URL ships in the APK, so anyone can call it. The allowlist +
rate limit cap the damage to the owner's free quota; if quota abuse is
seen, rotate the provider key and update the Worker secret.
