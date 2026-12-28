# MCP Hub setup — what is one-tap and what needs one-time browser setup

No MCP preset ever shows an API-key field in the app.

| Preset | How it connects | Status |
|---|---|---|
| GitHub | Nexus Agent 6682 device flow | One-tap |
| Context7 | Hosted, keyless | One-tap |
| Exa | Hosted, keyless direct from phone | One-tap |
| Notion | OAuth 2.0 + PKCE, dynamic client registration, browser sign-in | One-tap (phone proof pending) |
| Android Skills | Bundled offline skill rules on-device | One-tap, offline |
| Obscura Alternative | On-device page fetch; search via Exa/Tavily | One-tap |
| Tavily | Server proxy holds the key as a secret; Cloudflare Worker ready to replace it | One-tap via shipped proxy; Cloudflare deploy pending |
| Google Workspace | Play Services AuthorizationClient, owner's Android client (project freedive-519107), read-only search scope; Gmail send via just-in-time `gmail.send` after in-app approval | One-tap (phone proof pending) |
| Custom MCP | Any HTTPS MCP URL (no key field) | Manual URL |
| Shizuku / Termux | Local 127.0.0.1 bridge | Local only |

## Tavily via Cloudflare proxy (one-time, free, no card)

See `worker/mcp-proxy/README.md`. Summary: deploy the Worker, add
`TAVILY_API_KEY` (and optionally `EXA_API_KEY`) as Worker **secrets** —
typed directly into Cloudflare, never in chat or git — then set
`MCP_PROXY_BASE_URL` in `RemoteMcpClient.kt` to the Worker URL and
rebuild. The Worker allowlists read-only tools, clamps results,
rate-limits per IP, and caps tool calls at 30/day per route so the
public proxy URL cannot burn the whole free quota. Rotate the provider
key if abuse is seen. A Tavily key that was ever pasted in chat must be
revoked, not reused.

## Google Workspace (one-time, free, no card)

Google has no shared OAuth client and no dynamic registration, so the
owner creates one client once:

1. Google Cloud console → **Personal mode onboarding** (official guide:
   https://developers.google.com/workspace/guides/configure-mcp-servers).
   It creates the project, enables the Workspace APIs + MCP services,
   and creates the OAuth client. No app verification, no billing.
2. Application type **Android**, name `Freedive`, package
   `dev.freedive.control`, SHA-1 of the release signing key.
3. Confirm **"Use this client for an AI-powered agent"** is ticked.
4. No Client ID goes into the app: Play Services matches the Android
   client by package + signing SHA-1. Enable the Gmail/Drive/Calendar APIs
   and their MCP services in the same project, and add the read-only scopes
   (gmail.readonly, drive.readonly, calendar.calendarlist.readonly,
   calendar.events.readonly) to the consent screen.
5. For Gmail **send** from chat, also add the `gmail.send` scope under
   **Google Auth Platform → Data Access** in the same project, and keep the
   Gmail API enabled. The app requests `gmail.send` just-in-time, only
   after the user approves the exact recipient/subject/body in a dialog;
   the recipient must be an address the user wrote in their own message.
   Nothing is ever sent automatically, and no modify/delete scope is used.

Endpoints are per product (`gmailmcp.googleapis.com/mcp/v1self`,
`drivemcp.googleapis.com/mcp/v1self`,
`calendarmcp.googleapis.com/mcp/v1self`, …). The `/mcp/v1self` variants
work without MCP form elicitation. Standard Tier is free
(5,000 requests/day/project/product); do not enroll in Scaled Tier.
This is owner-only: distributing Google sign-in to other users would
need consent-screen verification and, for Gmail restricted scopes, a
CASA assessment.

## Notion redirect note

The app registers redirect URI `dev.freedive.control:/oauth/notion`
(reverse-DNS private-use scheme, RFC 8252) via dynamic client
registration and validates `state` + a 10-minute expiry on return.
If Notion's authorization server refuses private-use schemes on the
phone, the fallbacks are a loopback redirect
(`http://127.0.0.1:<port>/oauth/notion`) or an HTTPS App Link — the
app shows an honest sign-in failure until then, never a fake connect.

## Website / app build & deploy via GitHub

1. Connect GitHub in MCP Hub, create a repository there (public for a free
   GitHub Pages website), and bind it to the chat.
2. In chat, ask Pip to write the site/app files; each file push needs your
   approval. Model proposals under `.github/workflows/` are blocked.
3. In MCP Hub tap **Deploy website (GitHub Pages)** — pushes the built-in
   Pages workflow, enables Pages, and starts the deploy; the public site URL
   is shown. Or tap **Build Android APK (GitHub Actions)** for a Gradle
   Android project — the debug APK appears as a workflow artifact.
