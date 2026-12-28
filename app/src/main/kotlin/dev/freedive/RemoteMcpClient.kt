package dev.freedive

import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

private const val MCP_REMOTE_MAX_BYTES = 256 * 1024
private const val GITHUB_MAX_BYTES = 128 * 1024
private const val GITHUB_API_BASE = "https://api.github.com"

// Server-side Tavily MCP proxy (key = TAVILY_API_KEY env on the
// server). Same origin as the free lanes; pairing header auth.
internal const val TAVILY_PROXY_URL = "$FREE_ORIGIN/api/free/mcp/tavily"

internal fun isTavilyProxyUrl(url: String): Boolean =
    url.trim() == TAVILY_PROXY_URL || url.trim() == mcpProxyUrl("/tavily")

private val ownerRepoRegex = Regex("""^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$""")
private val branchRegex = Regex("""^[A-Za-z0-9_./-]{1,128}$""")
private val workflowFileRegex = Regex("""^[A-Za-z0-9_.-]{1,100}\.ya?ml$""")

// How a preset can honestly be connected from the phone. READY presets ship with a
// working hosted URL and need no key; the others must say so instead of faking a connect.
// No preset ever shows an API-key field: key-based services go through the
// Cloudflare Worker proxy (worker/mcp-proxy), OAuth services sign in in the
// browser, and offline presets run on-device.
internal enum class McpPresetAvailability {
    READY_NO_KEY, NEEDS_KEY, NEEDS_OAUTH, OAUTH_READY, OFFLINE_READY, PROXY_PENDING,
    SETUP_PENDING, LOCAL_ONLY, CUSTOM
}

// Cloudflare Worker proxy base URL. The deployed Worker
// (freedive-mcp-proxy) holds TAVILY_API_KEY / EXA_API_KEY as secrets and
// serves POST /tavily and POST /exa; the URL is not a secret and keys
// never ship in the APK. Blank would fall back to the server proxy.
internal const val MCP_PROXY_BASE_URL = "https://freedive-mcp-proxy.faridahmed6682.workers.dev"

internal fun mcpProxyUrl(route: String): String =
    if (MCP_PROXY_BASE_URL.isBlank()) "" else MCP_PROXY_BASE_URL.trimEnd('/') + route

// Google Workspace MCP: owner's Android OAuth client in Google Cloud
// (project freedive-519107) is matched by package + signing SHA-1 via Play
// Services, so no Client ID ships in the APK and no field is shown.
internal val googleWorkspaceMcpEndpoints = listOf(
    "https://gmailmcp.googleapis.com/mcp/v1self",
    "https://drivemcp.googleapis.com/mcp/v1self",
    "https://calendarmcp.googleapis.com/mcp/v1self",
    "https://docsmcp.googleapis.com/mcp/v1self",
    "https://sheetsmcp.googleapis.com/mcp/v1self"
)

internal enum class McpConnectorPreset(
    val title: String,
    val descriptionRes: Int,
    val defaultUrl: String = "",
    val repoHint: String = "",
    val availability: McpPresetAvailability = McpPresetAvailability.CUSTOM
) {
    GITHUB("GitHub", R.string.mcp_connector_github_desc, "https://api.github.com", "github/github-mcp-server"),
    CONTEXT7("Context7", R.string.mcp_connector_context7_desc, "https://mcp.context7.com/mcp", "upstash/context7", McpPresetAvailability.READY_NO_KEY),
    ANDROID_SKILLS("Android Skills", R.string.mcp_connector_android_skills_desc, "", "skydoves/android-skills-mcp", McpPresetAvailability.OFFLINE_READY),
    OBSCURA("Obscura Alternative", R.string.mcp_connector_obscura_desc, "", "h4ckf0r0day/obscura", McpPresetAvailability.OFFLINE_READY),
    TAVILY("Tavily Search", R.string.mcp_connector_tavily_desc, TAVILY_PROXY_URL, "", McpPresetAvailability.READY_NO_KEY),
    EXA("Exa Search", R.string.mcp_connector_exa_desc, "https://mcp.exa.ai/mcp", "", McpPresetAvailability.READY_NO_KEY),
    NOTION("Notion", R.string.mcp_connector_notion_desc, "https://mcp.notion.com/mcp", "makenotion/notion-mcp-server", McpPresetAvailability.OAUTH_READY),
    GOOGLE_WORKSPACE("Google Workspace", R.string.mcp_connector_workspace_desc, GOOGLE_MCP_GMAIL_URL, "taylorwilsdon/google_workspace_mcp", McpPresetAvailability.OAUTH_READY),
    SHIZUKU_TERMUX("Shizuku / Termux (Local)", R.string.mcp_connector_shizuku_desc, "http://127.0.0.1:8787/mcp", "shizzgar/shizuku-mcp", McpPresetAvailability.LOCAL_ONLY),
    CUSTOM("Custom MCP", R.string.mcp_connector_custom_desc, "", "")
}

internal fun effectiveAvailability(preset: McpConnectorPreset): McpPresetAvailability =
    preset.availability

// The URL a preset actually connects to. Tavily goes through a key-holding
// proxy: the Cloudflare Worker once MCP_PROXY_BASE_URL is set, otherwise
// the already-shipped server proxy. Never direct with an app-side key.
internal fun presetConnectUrl(preset: McpConnectorPreset): String =
    if (preset == McpConnectorPreset.TAVILY) {
        mcpProxyUrl("/tavily").ifBlank { TAVILY_PROXY_URL }
    } else {
        preset.defaultUrl
    }

// Validates MCP endpoint URLs: HTTPS everywhere, or loopback HTTP (127.0.0.1) without a token.
internal fun isValidMcpEndpoint(rawUrl: String, token: String = ""): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.length !in 1..512) return false
    if (token.length > MAX_API_KEY_LENGTH || !token.all { it in '!'..'~' }) return false
    val uri = try {
        URI(trimmed)
    } catch (_: URISyntaxException) {
        return false
    }
    val host = uri.host ?: return false
    val isHttps = uri.scheme == "https"
    val isLoopback = uri.scheme == "http" && host == "127.0.0.1" && token.isEmpty()
    if (!isHttps && !isLoopback) return false
    if (uri.port != -1 && uri.port !in 1..65535) return false
    if (uri.rawFragment != null || uri.userInfo != null) return false
    // API keys must travel in headers, never in the URL query.
    val query = uri.rawQuery?.lowercase().orEmpty()
    if (listOf("apikey", "api_key", "token=", "key=").any { it in query }) return false
    return true
}

internal fun isValidGitHubRepo(ownerRepo: String): Boolean {
    val trimmed = ownerRepo.trim()
    if (!ownerRepoRegex.matches(trimmed)) return false
    val (owner, repo) = trimmed.split('/', limit = 2)
    return owner !in setOf(".", "..") && repo !in setOf(".", "..")
}

internal fun isValidGitHubBranch(branch: String): Boolean {
    val trimmed = branch.trim()
    return branchRegex.matches(trimmed) && !trimmed.contains("..") && !trimmed.startsWith('/') && !trimmed.endsWith('/')
}

internal fun isValidWorkflowFile(file: String): Boolean =
    workflowFileRegex.matches(file.trim())

internal class McpConnectorState(
    val preset: McpConnectorPreset,
    val url: String,
    val token: String = "",
    val connected: Boolean = false,
    val toolCount: Int = 0,
    val lastError: Boolean = false
) {
    override fun toString(): String = "McpConnectorState(${preset.name}, connected=$connected, tools=$toolCount)"
}

internal data class GitHubSyncSnapshot(
    val commitSummary: String,
    val ciSummary: String,
    val latestReleaseTag: String? = null,
    val latestReleaseUrl: String? = null,
    val checkedAtMs: Long = System.currentTimeMillis()
)

internal class GitHubSessionState(
    val username: String = "",
    val token: String = "",
    val ownerRepo: String = "",
    val branch: String = "main",
    val workflowFile: String = "android.yml",
    val snapshot: GitHubSyncSnapshot? = null,
    val authLabel: String = "",
    val accessibleRepos: List<String> = emptyList()
) {
    val connected: Boolean get() = username.isNotBlank() && token.isNotBlank()
    override fun toString(): String =
        "GitHubSessionState(connected=$connected, repo=$ownerRepo, branch=$branch, token=redacted)"
}

// Holds all MCP Hub session state strictly in memory (tokens never touch disk or logs).
internal object McpSessionStore {
    @Volatile var github = GitHubSessionState()
    private val connectors = LinkedHashMap<McpConnectorPreset, McpConnectorState>()
    @Volatile var localToken: McpPairingToken = McpPairingToken.generate()
    @Volatile var localHost: KotlinSdkMcpHost? = null
    val approvalQueue = McpApprovalQueue()
    @Volatile private var cacheRef: McpOnDemandCache? = null
    @Volatile var memoryStore = McpMemoryStore()
        private set
    val thinkingTrace = SequentialThinkingTrace()
    @Volatile var fetchClient = SafeWebFetchClient()
        private set

    @Synchronized
    fun ensureCache(cache: McpOnDemandCache): McpOnDemandCache {
        if (cacheRef !== cache) {
            cacheRef = cache
            memoryStore = McpMemoryStore(cache)
            fetchClient = SafeWebFetchClient(cache)
        }
        cache.pruneExpired()
        return cache
    }

    @Synchronized
    fun connectedPresetSet(): Set<McpConnectorPreset> {
        val result = LinkedHashSet<McpConnectorPreset>()
        if (github.connected) result.add(McpConnectorPreset.GITHUB)
        for ((preset, state) in connectors) {
            if (state.connected) result.add(preset)
        }
        return result
    }

    @Synchronized
    fun connector(preset: McpConnectorPreset): McpConnectorState? = connectors[preset]

    @Synchronized
    fun putConnector(state: McpConnectorState) {
        connectors[state.preset] = state
    }

    @Synchronized
    fun removeConnector(preset: McpConnectorPreset) {
        connectors.remove(preset)
    }

    @Synchronized
    fun connectedCount(): Int {
        var count = connectors.values.count { it.connected }
        if (github.connected) count++
        if (localHost != null) count++
        return count
    }

    @Synchronized
    fun rotateLocalToken(): McpPairingToken {
        stopLocalHost()
        approvalQueue.cancelAll("Pairing token rotated.")
        return McpPairingToken.generate().also { localToken = it }
    }

    @Synchronized
    fun startLocalHost(
        backend: MobileMcpBackend,
        driver: AccessibilityBridgeDriver
    ): KotlinSdkMcpHost {
        localHost?.let { return it }
        val host = KotlinSdkMcpHost(
            backend = backend,
            driver = driver,
            queue = approvalQueue,
            token = localToken,
            memory = memoryStore,
            thinking = thinkingTrace,
            fetcher = fetchClient
        )
        host.start()
        localHost = host
        return host
    }

    @Synchronized
    fun stopLocalHost() {
        approvalQueue.cancelAll("MCP bridge stopped.")
        localHost?.close()
        localHost = null
    }
}

internal data class RemoteMcpProbeResult(
    val ok: Boolean,
    val toolNames: List<String> = emptyList(),
    val error: String? = null
)

internal data class RemoteMcpToolCallResult(
    val ok: Boolean,
    val text: String = "",
    val error: String? = null
)

private val remoteToolNameRegex = Regex("""^[A-Za-z0-9_.:-]{1,80}$""")
private val readOnlyToolWord = Regex(
    """(?:^|[_.-])(?:search|find|query|get|list|fetch|resolve|docs?|lookup|read|status|info|describe|show)(?:$|[_.-])""",
    RegexOption.IGNORE_CASE
)
private val mutatingToolWord = Regex(
    """(?:^|[_.-])(?:delete|del|remove|send|post|create|update|write|edit|patch|put|exec|shell|bash|cmd|run|install|uninstall|push|commit|merge|deploy|pay|buy|transfer|grant|auth|login|logout|tap|click|type|swipe|scroll|drop|reset)(?:$|[_.-])""",
    RegexOption.IGNORE_CASE
)

// Automatic in-app chat execution is restricted strictly to read-only/search remote tools.
internal fun isSafeReadOnlyRemoteTool(toolName: String): Boolean {
    val clean = toolName.trim()
    if (!remoteToolNameRegex.matches(clean)) return false
    if (mutatingToolWord.containsMatchIn(clean)) return false
    return readOnlyToolWord.containsMatchIn(clean)
}

// Lightweight JSON-RPC 2.0 HTTP MCP client (no redirects, bounded reads, zero heavy SDKs).
// Speaks Streamable HTTP properly: initialize -> notifications/initialized -> tools/list|call,
// carrying Mcp-Session-Id and MCP-Protocol-Version on every request after initialize.
internal class RemoteMcpClient(
    private val client: OkHttpClient = defaultMcpHttpClient(),
    // Visitor pairing for the Tavily proxy only. Resolved lazily on
    // the calling (background) thread; null = no pairing available,
    // the proxy then answers 401 and the probe fails honestly.
    private val pairingHeader: (() -> String?)? = null,
    // Render free tier can take 30-60s to wake; the proxy needs the
    // free-lane timeout shape, not the 20s remote-MCP one.
    private val proxyClient: OkHttpClient = defaultMcpHttpClient(proxyTimeouts = true)
) {
    private data class RpcReply(val json: JSONObject?, val sessionId: String?, val httpCode: Int, val protocolVersion: String = MCP_PROTOCOL_VERSION)

    private fun initialize(url: String, token: String): RpcReply {
        val initBody = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "initialize")
            .put(
                "params",
                JSONObject()
                    .put("protocolVersion", MCP_PROTOCOL_VERSION)
                    .put("capabilities", JSONObject())
                    .put("clientInfo", JSONObject().put("name", "freedive-android").put("version", "1.0"))
            )
        val raw = postJsonRpc(url, token, initBody, sessionId = null)
        val negotiated = raw.json?.optJSONObject("result")?.optString("protocolVersion")
            ?.takeIf { it.isNotBlank() } ?: MCP_PROTOCOL_VERSION
        val reply = raw.copy(protocolVersion = negotiated)
        if (reply.json == null || reply.json.has("error") ||
            reply.json.optJSONObject("result") == null
        ) return reply.copy(json = null)
        // Best-effort: stateless servers may answer 202/empty; session servers require it.
        postJsonRpc(
            url, token,
            JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"),
            sessionId = reply.sessionId,
            protocolVersion = reply.protocolVersion
        )
        return reply
    }

    fun probe(url: String, token: String = ""): RemoteMcpProbeResult {
        val cleanUrl = url.trim()
        val cleanToken = token.trim()
        if (!isValidMcpEndpoint(cleanUrl, cleanToken)) {
            return RemoteMcpProbeResult(false, error = "invalid_url")
        }
        val init = initialize(cleanUrl, cleanToken)
        if (init.json == null || init.json.has("error")) {
            return RemoteMcpProbeResult(false, error = errorFor(init.httpCode))
        }
        val listBody = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 2)
            .put("method", "tools/list")
            .put("params", JSONObject())
        val listReply = postJsonRpc(cleanUrl, cleanToken, listBody, init.sessionId, init.protocolVersion)
        val listJson = listReply.json
            ?: return RemoteMcpProbeResult(false, error = errorFor(listReply.httpCode, "tools_list_failed"))
        if (listJson.has("error")) {
            return RemoteMcpProbeResult(false, error = "tools_list_failed")
        }
        val tools = listJson.optJSONObject("result")?.optJSONArray("tools")
            ?: return RemoteMcpProbeResult(false, error = "tools_list_failed")
        val names = mutableListOf<String>()
        for (i in 0 until tools.length()) {
            val name = tools.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }
            if (name != null) names.add(name)
        }
        // Honest state: a server that lists no tools is not "Connected".
        if (names.isEmpty()) return RemoteMcpProbeResult(false, error = "no_tools")
        return RemoteMcpProbeResult(true, names)
    }

    fun callTool(
        url: String,
        token: String,
        toolName: String,
        arguments: JSONObject,
        readOnlyOnly: Boolean = true,
        maxTextChars: Int = 1_200
    ): RemoteMcpToolCallResult {
        val cleanUrl = url.trim()
        val cleanToken = token.trim()
        val cleanTool = toolName.trim()
        if (!isValidMcpEndpoint(cleanUrl, cleanToken)) {
            return RemoteMcpToolCallResult(false, error = "invalid_url")
        }
        if (!remoteToolNameRegex.matches(cleanTool)) {
            return RemoteMcpToolCallResult(false, error = "invalid_tool_name")
        }
        if (readOnlyOnly && !isSafeReadOnlyRemoteTool(cleanTool)) {
            return RemoteMcpToolCallResult(false, error = "tool_not_read_only")
        }
        val init = initialize(cleanUrl, cleanToken)
        if (init.json == null || init.json.has("error")) {
            return RemoteMcpToolCallResult(false, error = errorFor(init.httpCode))
        }
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 3)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", cleanTool)
                    .put("arguments", arguments)
            )
        val rpc = postJsonRpc(cleanUrl, cleanToken, body, init.sessionId, init.protocolVersion)
        val reply = rpc.json
            ?: return RemoteMcpToolCallResult(false, error = errorFor(rpc.httpCode))
        if (reply.has("error")) {
            return RemoteMcpToolCallResult(false, error = "remote_error")
        }
        val resultObj = reply.optJSONObject("result")
            ?: return RemoteMcpToolCallResult(false, error = "malformed_reply")
        if (resultObj.optBoolean("isError", false)) {
            return RemoteMcpToolCallResult(false, error = "tool_error")
        }
        // Some servers (Tavily) report auth failures as HTTP 200 with an error field
        // inside structuredContent / text instead of isError. Treat that as failure.
        if (resultObj.optJSONObject("structuredContent")?.has("error") == true) {
            return RemoteMcpToolCallResult(false, error = "tool_error")
        }
        val contentArr = resultObj.optJSONArray("content")
        val text = if (contentArr != null && contentArr.length() > 0) {
            buildString {
                for (i in 0 until minOf(contentArr.length(), 4)) {
                    val item = contentArr.optJSONObject(i) ?: continue
                    val part = item.optString("text")
                    if (part.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(part)
                    }
                }
            }.trim()
        } else {
            resultObj.toString()
        }
        if (text.startsWith("{") && runCatching { JSONObject(text).has("error") }.getOrDefault(false)) {
            return RemoteMcpToolCallResult(false, error = "tool_error")
        }
        return RemoteMcpToolCallResult(true, text.take(maxTextChars))
    }

    private fun errorFor(httpCode: Int, fallback: String = "unreachable"): String = when (httpCode) {
        401, 403 -> "unauthorized"
        429 -> "rate_limited"
        else -> fallback
    }

    private fun postJsonRpc(
        url: String,
        token: String,
        payload: JSONObject,
        sessionId: String?,
        protocolVersion: String = MCP_PROTOCOL_VERSION
    ): RpcReply = try {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", protocolVersion)
            .apply {
                if (sessionId != null) header("Mcp-Session-Id", sessionId)
                if (isTavilyProxyUrl(url)) {
                    // A Tavily key must never be sent from the app, so any
                    // stored token is ignored for proxy URLs. The visitor
                    // pairing header goes only to the server proxy, not to
                    // the Cloudflare Worker route.
                    if (url.trim() == TAVILY_PROXY_URL) {
                        pairingHeader?.invoke()?.takeIf { it.isNotBlank() }
                            ?.let { header("x-nexus-pairing", it) }
                    }
                } else if (token.isNotEmpty()) {
                    // Exa expects its key in x-api-key, not Authorization.
                    if (url.contains("mcp.exa.ai")) header("x-api-key", token)
                    else header("Authorization", "Bearer $token")
                }
            }
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        (if (isTavilyProxyUrl(url)) proxyClient else client).newCall(req).execute().use { res ->
            val sid = res.header("Mcp-Session-Id") ?: sessionId
            if (res.code !in 200..299) return@use RpcReply(null, sid, res.code)
            val bytes = res.body.byteStream().boundedBytes(MCP_REMOTE_MAX_BYTES)
                ?: return@use RpcReply(null, sid, res.code)
            val raw = bytes.decodeToString(throwOnInvalidSequence = true).trim()
            if (raw.isEmpty()) return@use RpcReply(JSONObject(), sid, res.code)
            val jsonText = if (raw.startsWith("{")) raw
                else extractSseJson(raw, payload.optInt("id", -1))
                ?: return@use RpcReply(null, sid, res.code)
            RpcReply(JSONObject(jsonText), sid, res.code)
        }
    } catch (_: Exception) {
        RpcReply(null, sessionId, 0)
    }

    private fun extractSseJson(raw: String, requestId: Int): String? {
        var fallback: String? = null
        for (line in raw.lineSequence()) {
            if (!line.startsWith("data:")) continue
            val candidate = line.removePrefix("data:").trim()
            if (!candidate.startsWith("{")) continue
            val parsed = runCatching { JSONObject(candidate) }.getOrNull() ?: continue
            // Skip server notifications; the reply carries our request id.
            if (requestId >= 0 && parsed.optInt("id", -2) == requestId) return candidate
            if (fallback == null && (parsed.has("result") || parsed.has("error"))) fallback = candidate
        }
        return fallback
    }
}

// REST client for GitHub sync tab (strict HTTPS api.github.com, bounded replies, no token logging).
internal class GitHubSyncClient(
    private val client: OkHttpClient = defaultMcpHttpClient()
) {
    fun verifyAccount(token: String): String? {
        val clean = token.trim()
        if (clean.isEmpty() || clean.length > MAX_API_KEY_LENGTH || !clean.all { it in '!'..'~' }) return null
        val json = getJson("$GITHUB_API_BASE/user", clean) ?: return null
        return json.optString("login").takeIf { it.isNotBlank() }
    }

    // Lists repos accessible via either a GitHub App user token (ghu_) or a PAT.
    fun listAccessibleRepos(token: String): List<String> {
        val clean = token.trim()
        if (clean.isEmpty()) return emptyList()
        val found = LinkedHashSet<String>()
        getJsonArray("$GITHUB_API_BASE/user/repos?sort=updated&per_page=50", clean)?.let { arr ->
            for (i in 0 until arr.length()) {
                val full = arr.optJSONObject(i)?.optString("full_name").orEmpty()
                if (isValidGitHubRepo(full)) found.add(full)
            }
        }
        val installs = getJson("$GITHUB_API_BASE/user/installations", clean)?.optJSONArray("installations")
        if (installs != null) {
            for (i in 0 until minOf(installs.length(), 10)) {
                val id = installs.optJSONObject(i)?.optLong("id", -1L) ?: -1L
                if (id <= 0L) continue
                val repos = getJson("$GITHUB_API_BASE/user/installations/$id/repositories?per_page=50", clean)
                    ?.optJSONArray("repositories") ?: continue
                for (j in 0 until repos.length()) {
                    val full = repos.optJSONObject(j)?.optString("full_name").orEmpty()
                    if (isValidGitHubRepo(full)) found.add(full)
                }
            }
        }
        return found.toList()
    }

    fun fetchStatus(token: String, ownerRepo: String, branch: String): GitHubSyncSnapshot? {
        val cleanRepo = ownerRepo.trim()
        val cleanBranch = branch.trim()
        if (!isValidGitHubRepo(cleanRepo) || !isValidGitHubBranch(cleanBranch)) return null
        val branchJson = getJson("$GITHUB_API_BASE/repos/$cleanRepo/branches/$cleanBranch", token) ?: return null
        val commitObj = branchJson.optJSONObject("commit")
        val sha = commitObj?.optString("sha")?.take(7).orEmpty()
        val message = commitObj?.optJSONObject("commit")?.optString("message")
            ?.lineSequence()?.firstOrNull()?.trim()?.take(72).orEmpty()
        val commitSummary = listOf(sha, message).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { "OK" }

        val runsJson = getJson(
            "$GITHUB_API_BASE/repos/$cleanRepo/actions/runs?branch=$cleanBranch&per_page=1", token
        )
        val firstRun = runsJson?.optJSONArray("workflow_runs")?.optJSONObject(0)
        val ciSummary = if (firstRun == null) {
            "none"
        } else {
            val status = firstRun.optString("status")
            val conclusion = firstRun.optString("conclusion")
            if (conclusion.isNotBlank() && conclusion != "null") conclusion else status.ifBlank { "unknown" }
        }

        val releaseJson = getJson("$GITHUB_API_BASE/repos/$cleanRepo/releases/latest", token)
        val releaseTag = releaseJson?.optString("tag_name")?.takeIf { it.isNotBlank() }
        val releaseUrl = releaseJson?.optString("html_url")?.takeIf { it.startsWith("https://github.com/") }
        return GitHubSyncSnapshot(commitSummary, ciSummary, releaseTag, releaseUrl)
    }

    fun dispatchWorkflow(token: String, ownerRepo: String, workflowFile: String, branch: String): Boolean {
        val cleanRepo = ownerRepo.trim()
        val cleanBranch = branch.trim()
        val cleanFile = workflowFile.trim()
        if (!isValidGitHubRepo(cleanRepo) || !isValidGitHubBranch(cleanBranch) || !isValidWorkflowFile(cleanFile)) {
            return false
        }
        return try {
            val body = JSONObject().put("ref", cleanBranch).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url("$GITHUB_API_BASE/repos/$cleanRepo/actions/workflows/$cleanFile/dispatches")
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer ${token.trim()}")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .post(body)
                .build()
            client.newCall(req).execute().use { it.code == 204 || it.code in 200..299 }
        } catch (_: Exception) {
            false
        }
    }

    fun createRepository(
        token: String,
        name: String,
        description: String = "",
        isPrivate: Boolean = true,
        autoInit: Boolean = true
    ): GitHubRepoCreated? {
        val cleanToken = token.trim()
        val cleanName = name.trim()
        val cleanDesc = description.trim().take(MAX_GITHUB_REPO_DESC_CHARS)
        if (cleanToken.isEmpty() || !isValidNewRepoName(cleanName)) return null
        return try {
            val payload = JSONObject()
                .put("name", cleanName)
                .put("private", isPrivate)
                .put("auto_init", autoInit)
                .apply { if (cleanDesc.isNotEmpty()) put("description", cleanDesc) }
            val req = Request.Builder()
                .url("$GITHUB_API_BASE/user/repos")
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer $cleanToken")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { res ->
                if (res.code !in 200..299) return@use null
                val bytes = res.body.byteStream().boundedBytes(GITHUB_MAX_BYTES) ?: return@use null
                val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
                val full = json.optString("full_name")
                val defaultBranch = json.optString("default_branch").ifBlank { "main" }
                val htmlUrl = json.optString("html_url")
                if (!isValidGitHubRepo(full) || !htmlUrl.startsWith("https://github.com/")) return@use null
                GitHubRepoCreated(full, defaultBranch, json.optBoolean("private", isPrivate), htmlUrl)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun listRepoFiles(token: String, ownerRepo: String, branch: String, path: String = ""): List<String> {
        val cleanRepo = ownerRepo.trim()
        val cleanBranch = branch.trim()
        val cleanPath = path.trim()
        if (!isValidGitHubRepo(cleanRepo) || !isValidGitHubBranch(cleanBranch)) return emptyList()
        if (cleanPath.isNotEmpty() && !isValidGitHubFilePath(cleanPath)) return emptyList()
        val url = contentsUrl(cleanRepo, cleanPath, cleanBranch) ?: return emptyList()
        val arr = getJsonArray(url, token) ?: return emptyList()
        val entries = mutableListOf<String>()
        for (i in 0 until minOf(arr.length(), 40)) {
            val item = arr.optJSONObject(i) ?: continue
            val itemPath = item.optString("path").takeIf { it.isNotBlank() } ?: continue
            val type = item.optString("type")
            entries.add(if (type == "dir") "$itemPath/" else itemPath)
        }
        return entries
    }

    // true = file exists, false = confirmed absent (404), null = unknown.
    fun repoFileExists(token: String, ownerRepo: String, branch: String, path: String): Boolean? {
        val cleanRepo = ownerRepo.trim()
        val cleanBranch = branch.trim()
        val cleanPath = path.trim()
        if (!isValidGitHubRepo(cleanRepo) || !isValidGitHubBranch(cleanBranch) ||
            !isValidGitHubFilePath(cleanPath)
        ) return null
        val url = contentsUrl(cleanRepo, cleanPath, cleanBranch) ?: return null
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer ${token.trim()}") }
                .get()
                .build()
            client.newCall(req).execute().use { res ->
                when {
                    res.code in 200..299 -> true
                    res.code == 404 -> false
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun readRepoFile(token: String, ownerRepo: String, branch: String, path: String): GitHubFileContent? {
        val cleanRepo = ownerRepo.trim()
        val cleanBranch = branch.trim()
        val cleanPath = path.trim()
        if (!isValidGitHubRepo(cleanRepo) || !isValidGitHubBranch(cleanBranch) || !isValidGitHubFilePath(cleanPath)) {
            return null
        }
        val url = contentsUrl(cleanRepo, cleanPath, cleanBranch) ?: return null
        val json = getJson(url, token) ?: return null
        if (json.optString("type") != "file") return null
        val sha = json.optString("sha").takeIf { it.isNotBlank() } ?: return null
        val encoded = json.optString("content")
        val decoded = if (json.optString("encoding") == "base64") decodeBase64Utf8(encoded) else null
        return decoded?.let { GitHubFileContent(cleanPath, sha, it) }
    }

    fun pushFile(
        token: String,
        ownerRepo: String,
        branch: String,
        path: String,
        content: String,
        commitMessage: String
    ): GitHubWriteResult {
        val cleanToken = token.trim()
        val cleanRepo = ownerRepo.trim()
        val cleanBranch = branch.trim()
        val cleanPath = path.trim()
        val cleanMsg = commitMessage.trim()
        if (cleanToken.isEmpty()) return GitHubWriteResult.Error("missing_token")
        if (!isValidGitHubRepo(cleanRepo) || !isValidGitHubBranch(cleanBranch)) return GitHubWriteResult.Error("invalid_repo")
        if (!isValidGitHubFilePath(cleanPath)) return GitHubWriteResult.Error("invalid_path")
        if (cleanMsg.isBlank() || cleanMsg.length > 160) return GitHubWriteResult.Error("invalid_message")
        if (containsGitHubSecretLeak(cleanMsg)) return GitHubWriteResult.Error("secret_detected")
        if (content.toByteArray(Charsets.UTF_8).size > MAX_GITHUB_PUSH_BYTES) return GitHubWriteResult.Error("content_too_large")
        if (containsGitHubSecretLeak(content)) return GitHubWriteResult.Error("secret_detected")
        val url = contentsUrl(cleanRepo, cleanPath, null) ?: return GitHubWriteResult.Error("invalid_url")
        val existingSha = contentsUrl(cleanRepo, cleanPath, cleanBranch)?.let { getJson(it, cleanToken)?.optString("sha")?.takeIf { s -> s.isNotBlank() } }
        return try {
            val payload = JSONObject()
                .put("message", cleanMsg)
                .put("content", encodeBase64Utf8(content))
                .put("branch", cleanBranch)
                .apply { existingSha?.let { put("sha", it) } }
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer $cleanToken")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .put(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { res ->
                if (res.code !in 200..299) return@use GitHubWriteResult.Error("http_${res.code}")
                val bytes = res.body.byteStream().boundedBytes(GITHUB_MAX_BYTES)
                val sha = bytes?.let {
                    runCatching {
                        JSONObject(it.decodeToString(throwOnInvalidSequence = true))
                            .optJSONObject("commit")?.optString("sha")?.take(7)
                    }.getOrNull()
                }.orEmpty()
                GitHubWriteResult.Ok(cleanPath, sha, deleted = false)
            }
        } catch (_: Exception) {
            GitHubWriteResult.Error("network")
        }
    }

    fun deleteFile(
        token: String,
        ownerRepo: String,
        branch: String,
        path: String,
        commitMessage: String
    ): GitHubWriteResult {
        val cleanToken = token.trim()
        val cleanRepo = ownerRepo.trim()
        val cleanBranch = branch.trim()
        val cleanPath = path.trim()
        val cleanMsg = commitMessage.trim()
        if (cleanToken.isEmpty()) return GitHubWriteResult.Error("missing_token")
        if (!isValidGitHubRepo(cleanRepo) || !isValidGitHubBranch(cleanBranch)) return GitHubWriteResult.Error("invalid_repo")
        if (!isValidGitHubFilePath(cleanPath)) return GitHubWriteResult.Error("invalid_path")
        if (cleanMsg.isBlank() || cleanMsg.length > 160) return GitHubWriteResult.Error("invalid_message")
        if (containsGitHubSecretLeak(cleanMsg)) return GitHubWriteResult.Error("secret_detected")
        val getUrl = contentsUrl(cleanRepo, cleanPath, cleanBranch) ?: return GitHubWriteResult.Error("invalid_url")
        val existingSha = getJson(getUrl, cleanToken)?.optString("sha")?.takeIf { it.isNotBlank() }
            ?: return GitHubWriteResult.Error("file_not_found")
        val url = contentsUrl(cleanRepo, cleanPath, null) ?: return GitHubWriteResult.Error("invalid_url")
        return try {
            val payload = JSONObject()
                .put("message", cleanMsg)
                .put("sha", existingSha)
                .put("branch", cleanBranch)
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer $cleanToken")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .delete(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { res ->
                if (res.code !in 200..299) return@use GitHubWriteResult.Error("http_${res.code}")
                val bytes = res.body.byteStream().boundedBytes(GITHUB_MAX_BYTES)
                val sha = bytes?.let {
                    runCatching {
                        JSONObject(it.decodeToString(throwOnInvalidSequence = true))
                            .optJSONObject("commit")?.optString("sha")?.take(7)
                    }.getOrNull()
                }.orEmpty()
                GitHubWriteResult.Ok(cleanPath, sha, deleted = true)
            }
        } catch (_: Exception) {
            GitHubWriteResult.Error("network")
        }
    }

    fun repoInfo(token: String, ownerRepo: String): Pair<Boolean, String>? {
        val cleanRepo = ownerRepo.trim()
        if (!isValidGitHubRepo(cleanRepo)) return null
        val json = getJson("$GITHUB_API_BASE/repos/$cleanRepo", token) ?: return null
        val branch = json.optString("default_branch").ifBlank { "main" }
        return json.optBoolean("private", true) to branch
    }

    // Enables GitHub Pages with the Actions build type. Returns an error
    // reason, or null on success. Free Pages needs a public repository.
    fun enablePages(token: String, ownerRepo: String): String? {
        val cleanRepo = ownerRepo.trim()
        if (token.isBlank()) return "missing_token"
        if (!isValidGitHubRepo(cleanRepo)) return "invalid_repo"
        val body = JSONObject().put("build_type", "workflow").toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        fun call(method: String): Int = try {
            val builder = Request.Builder()
                .url("$GITHUB_API_BASE/repos/$cleanRepo/pages")
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer ${token.trim()}")
                .header("X-GitHub-Api-Version", "2022-11-28")
            val req = if (method == "POST") builder.post(body).build() else builder.put(body).build()
            client.newCall(req).execute().use { it.code }
        } catch (_: Exception) {
            -1
        }
        val created = call("POST")
        if (created in 200..299) return null
        // 409: Pages already exists, switch its build type to workflow.
        if (created == 409) {
            val updated = call("PUT")
            if (updated in 200..299) return null
            return "http_$updated"
        }
        return if (created == -1) "network" else "http_$created"
    }

    fun fetchPages(token: String, ownerRepo: String): GitHubPagesInfo? {
        val cleanRepo = ownerRepo.trim()
        if (!isValidGitHubRepo(cleanRepo)) return null
        val json = getJson("$GITHUB_API_BASE/repos/$cleanRepo/pages", token) ?: return null
        val url = json.optString("html_url").takeIf { it.startsWith("https://") } ?: return null
        return GitHubPagesInfo(url, json.optString("status").ifBlank { "unknown" })
    }

    fun latestWorkflowRun(token: String, ownerRepo: String, workflowFile: String): GitHubRunInfo? {
        val cleanRepo = ownerRepo.trim()
        val cleanFile = workflowFile.trim()
        if (!isValidGitHubRepo(cleanRepo) || !isValidWorkflowFile(cleanFile)) return null
        val json = getJson(
            "$GITHUB_API_BASE/repos/$cleanRepo/actions/workflows/$cleanFile/runs?per_page=1", token
        ) ?: return null
        val run = json.optJSONArray("workflow_runs")?.optJSONObject(0) ?: return null
        val url = run.optString("html_url").takeIf { it.startsWith("https://github.com/") }.orEmpty()
        return GitHubRunInfo(run.optString("status"), run.optString("conclusion"), url)
    }

    private fun contentsUrl(ownerRepo: String, path: String, ref: String?): String? = try {
        val (owner, repo) = ownerRepo.split('/', limit = 2)
        val builder = "$GITHUB_API_BASE/repos".toHttpUrl().newBuilder()
            .addPathSegment(owner)
            .addPathSegment(repo)
            .addPathSegment("contents")
        if (path.isNotEmpty()) {
            for (segment in path.split('/')) {
                builder.addPathSegment(segment)
            }
        }
        if (!ref.isNullOrBlank()) builder.addQueryParameter("ref", ref)
        builder.build().toString()
    } catch (_: Exception) {
        null
    }

    private fun getJsonArray(url: String, token: String): JSONArray? = try {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer ${token.trim()}") }
            .get()
            .build()
        client.newCall(req).execute().use { res ->
            if (res.code !in 200..299) return@use null
            val bytes = res.body.byteStream().boundedBytes(GITHUB_MAX_BYTES) ?: return@use null
            JSONArray(bytes.decodeToString(throwOnInvalidSequence = true))
        }
    } catch (_: Exception) {
        null
    }

    private fun getJson(url: String, token: String): JSONObject? = try {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer ${token.trim()}") }
            .get()
            .build()
        client.newCall(req).execute().use { res ->
            if (res.code !in 200..299) return@use null
            val bytes = res.body.byteStream().boundedBytes(GITHUB_MAX_BYTES) ?: return@use null
            JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        }
    } catch (_: Exception) {
        null
    }
}

private fun defaultMcpHttpClient(proxyTimeouts: Boolean = false): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(if (proxyTimeouts) FREE_CONNECT_TIMEOUT_S else 10, TimeUnit.SECONDS)
    .readTimeout(if (proxyTimeouts) FREE_READ_TIMEOUT_S else 15, TimeUnit.SECONDS)
    .writeTimeout(10, TimeUnit.SECONDS)
    .callTimeout(if (proxyTimeouts) FREE_CALL_TIMEOUT_S else 20, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()
