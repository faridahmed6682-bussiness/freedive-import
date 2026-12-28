package dev.freedive

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_FETCH_HTML_BYTES = 128 * 1024
private const val MAX_FETCH_TEXT_CHARS = 6_000
private const val MAX_THOUGHT_STEPS = 12
private const val MAX_MEMORY_NOTE_CHARS = 400
private const val MAX_MEMORY_KEY_CHARS = 64

// On-demand, no-UI tool routing: activates only the tools needed for the current chat goal.
internal enum class OnDemandMcpTool(val wireName: String) {
    DEVICE_STATUS("device_status"),
    LIST_APPS("list_installed_apps"),
    SKILLS("search_skills"),
    PLAN("plan_mobile_goal"),
    MEMORY("memory"),
    SEQUENTIAL_THINK("sequential_think"),
    FETCH_URL("fetch_url"),
    UI_BRIDGE("read_ui_tree")
}

private val memoryKeywords = Regex(
    """\b(?:remember|recall|forget|memory|note|save this|what did i)\b|মনে রাখ|ভুলে যা|নোট|আগে বলেছিলাম|记住|忘记|笔记""",
    RegexOption.IGNORE_CASE
)
private val thinkKeywords = Regex(
    """\b(?:think|step by step|reason|compare|analyze|plan|debug|strategy)\b|ধাপে ধাপে|বিশ্লেষণ|প্ল্যান|তুলনা|思考|逐步|分析|计划""",
    RegexOption.IGNORE_CASE
)
private val fetchKeywords = Regex(
    """https?://\S+|\b(?:fetch|read page|summarize link|webpage|article|docs?)\b|লিঙ্ক|ওয়েবপেজ|পড়ে দেখাও|网页|链接|文档""",
    RegexOption.IGNORE_CASE
)
private val searchKeywords = Regex(
    """\b(?:search|look up|latest news|current news|web search|search online)\b|খুঁজ|সার্চ|খবর|搜索|查找""",
    RegexOption.IGNORE_CASE
)
private val deviceKeywords = Regex(
    """\b(?:battery|charging|wifi|online|network|screen|app|open|launch|installed)\b|ব্যাটারি|চার্জ|অ্যাপ|খোলো|电量|打开|应用""",
    RegexOption.IGNORE_CASE
)
private val skillKeywords = Regex(
    """\b(?:how to|guide|skill|tutorial|compose|gradle|kotlin|android)\b|কিভাবে|স্কিল|টিপস|技能|教程""",
    RegexOption.IGNORE_CASE
)

internal fun selectOnDemandMcpTools(
    goal: String,
    connectedPresets: Set<McpConnectorPreset> = emptySet()
): Pair<Set<OnDemandMcpTool>, Set<McpConnectorPreset>> {
    val clean = goal.trim()
    val tools = LinkedHashSet<OnDemandMcpTool>()
    val presets = LinkedHashSet<McpConnectorPreset>()

    if (clean.isEmpty()) return tools to presets
    if (memoryKeywords.containsMatchIn(clean)) tools.add(OnDemandMcpTool.MEMORY)
    if (thinkKeywords.containsMatchIn(clean)) {
        tools.add(OnDemandMcpTool.SEQUENTIAL_THINK)
        tools.add(OnDemandMcpTool.PLAN)
    }
    val personalSearch = Regex("""\b(?:my|mine)\b.*\b(?:notes?|memory|files?)\b|আমার.*(?:নোট|মেমোরি)""", RegexOption.IGNORE_CASE)
        .containsMatchIn(clean) &&
        !Regex("""\b(?:web|online|internet|news)\b|অনলাইন|খবর""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
    if (fetchKeywords.containsMatchIn(clean) || (searchKeywords.containsMatchIn(clean) && !personalSearch)) {
        if (fetchKeywords.containsMatchIn(clean)) tools.add(OnDemandMcpTool.FETCH_URL)
        // One search preset is enough: keyless Exa first, then Tavily.
        // Personal searches (my notes/memory) never leave the phone.
        if (!personalSearch) for (p in listOf(McpConnectorPreset.EXA, McpConnectorPreset.TAVILY, McpConnectorPreset.OBSCURA)) {
            if (p in connectedPresets) {
                presets.add(p)
                break
            }
        }
    }
    if (deviceKeywords.containsMatchIn(clean)) {
        tools.add(OnDemandMcpTool.DEVICE_STATUS)
        tools.add(OnDemandMcpTool.LIST_APPS)
        tools.add(OnDemandMcpTool.UI_BRIDGE)
        if (McpConnectorPreset.SHIZUKU_TERMUX in connectedPresets) presets.add(McpConnectorPreset.SHIZUKU_TERMUX)
    }
    if (skillKeywords.containsMatchIn(clean)) {
        tools.add(OnDemandMcpTool.SKILLS)
        for (p in listOf(McpConnectorPreset.ANDROID_SKILLS, McpConnectorPreset.CONTEXT7)) {
            if (p in connectedPresets) presets.add(p)
        }
    }
    if (clean.contains("github", true) || clean.contains("repo", true) || clean.contains("pr ", true) ||
        clean.contains("commit", true) || clean.contains("workflow", true)
    ) {
        if (McpConnectorPreset.GITHUB in connectedPresets) presets.add(McpConnectorPreset.GITHUB)
    }
    if (clean.contains("notion", true) && McpConnectorPreset.NOTION in connectedPresets) {
        presets.add(McpConnectorPreset.NOTION)
    }
    // On a send-intent turn, do not pull mailbox content into context:
    // it only widens the prompt-injection surface for the proposal.
    if ((clean.contains("gmail", true) || clean.contains("calendar", true) || clean.contains("drive", true)) &&
        McpConnectorPreset.GOOGLE_WORKSPACE in connectedPresets &&
        !hasExplicitEmailSendIntent(clean)
    ) {
        presets.add(McpConnectorPreset.GOOGLE_WORKSPACE)
    }
    return tools to presets
}

// Lightweight Knowledge-Graph Memory backed by the 24h auto-expiring cache (no secrets allowed).
internal class McpMemoryStore(private val cache: McpOnDemandCache? = null) {
    private val inMemory = LinkedHashMap<String, String>()

    @Synchronized
    fun save(rawKey: String, rawNote: String): Boolean {
        val key = rawKey.trim().lowercase().take(MAX_MEMORY_KEY_CHARS)
        val note = rawNote.trim().take(MAX_MEMORY_NOTE_CHARS)
        if (key.isEmpty() || note.isEmpty()) return false
        if (privateControl(key) || privateControl(note)) return false
        if (containsGitHubSecretLeak(key) || containsGitHubSecretLeak(note)) return false
        if (cache != null) {
            val payload = JSONObject().put("key", key).put("note", note).toString()
            return cache.put("mem", key, payload)
        }
        if (inMemory.size >= 32 && !inMemory.containsKey(key)) {
            val firstKey = inMemory.keys.first()
            inMemory.remove(firstKey)
        }
        inMemory[key] = note
        return true
    }

    @Synchronized
    fun recall(query: String = "", limit: Int = 8): List<Pair<String, String>> {
        val needle = query.trim().lowercase()
        val entries: List<Pair<String, String>> = if (cache != null) {
            cache.listNamespace("mem", limit = 32).mapNotNull { raw ->
                try {
                    val obj = JSONObject(raw)
                    val k = obj.optString("key").trim()
                    val v = obj.optString("note").trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) k to v else null
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            inMemory.entries.map { it.key to it.value }
        }
        return entries
            .filter { (k, v) -> needle.isEmpty() || k.contains(needle) || v.lowercase().contains(needle) }
            .take(limit.coerceIn(1, 20))
    }

    @Synchronized
    fun forget(rawKey: String): Boolean {
        val key = rawKey.trim().lowercase().take(MAX_MEMORY_KEY_CHARS)
        if (key.isEmpty()) return false
        return if (cache != null) cache.remove("mem", key) else inMemory.remove(key) != null
    }
}

// Lightweight Sequential Thinking trace (in-memory only, zero extra dependencies).
internal class SequentialThinkingTrace {
    private val steps = ArrayDeque<JSONObject>()

    @Synchronized
    fun record(thought: String, nextNeeded: Boolean, stepNumber: Int): JSONObject {
        val clean = thought.replace(Regex("""[\p{Cc}\p{Cf}]"""), " ").trim().take(480)
        val clampedStep = stepNumber.coerceIn(1, MAX_THOUGHT_STEPS)
        val entry = JSONObject()
            .put("step", clampedStep)
            .put("thought", clean)
            .put("nextThoughtNeeded", nextNeeded && clampedStep < MAX_THOUGHT_STEPS)
        steps.addLast(entry)
        while (steps.size > MAX_THOUGHT_STEPS) steps.removeFirst()
        return JSONObject()
            .put("step", clampedStep)
            .put("totalSteps", steps.size)
            .put("nextThoughtNeeded", nextNeeded && clampedStep < MAX_THOUGHT_STEPS)
            .put("history", JSONArray(steps.toList()))
    }

    @Synchronized
    fun clear() {
        steps.clear()
    }
}

// Strict HTTPS-only, SSRF-safe public URL validator for the Fetch MCP tool.
internal fun isSafePublicFetchUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.length !in 1..512) return false
    val uri = try {
        URI(trimmed)
    } catch (_: URISyntaxException) {
        return false
    }
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (uri.userInfo != null || uri.rawFragment != null) return false
    if (uri.port != -1 && uri.port != 443) return false
    val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
    if (host.isEmpty() || host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) return false
    if (host.startsWith("[") || host.contains(":")) return false // Block raw IPv6 literals for simplicity/safety
    if (isBlockedIpv4Literal(host)) return false
    return true
}

private fun isBlockedIpv4Literal(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val nums = parts.map { it.toIntOrNull() ?: return false }
    if (nums.any { it !in 0..255 }) return false
    val (a, b, _, _) = nums
    return a == 0 ||
        a == 10 ||
        a == 127 ||
        (a == 100 && b in 64..127) ||
        (a == 169 && b == 254) ||
        (a == 172 && b in 16..31) ||
        (a == 192 && b == 168) ||
        a >= 224
}

internal fun isPublicResolvedAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) return false
    val bytes = address.address
    if (bytes.size == 4) {
        val a = bytes[0].toInt() and 0xFF
        val b = bytes[1].toInt() and 0xFF
        if (a == 0 || a == 10 || a == 127 || (a == 100 && b in 64..127) ||
            (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || a >= 224
        ) return false
    } else if (bytes.size == 16) {
        val first = bytes[0].toInt() and 0xFF
        if ((first and 0xFE) == 0xFC) return false // fc00::/7 Unique Local
        // IPv4-mapped IPv6 ::ffff:a.b.c.d
        val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isV4Mapped) {
            val a = bytes[12].toInt() and 0xFF
            val b = bytes[13].toInt() and 0xFF
            if (a == 0 || a == 10 || a == 127 || (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) || a >= 224
            ) return false
        }
    }
    return true
}

// Strips scripts, styles, and tags into compact readable text/markdown-like output.
internal fun htmlToCleanText(raw: String, maxChars: Int = MAX_FETCH_TEXT_CHARS): String {
    val stripped = raw
        .replace(Regex("""(?is)<(script|style|noscript|svg|head)\b[^>]*>.*?</\1>"""), " ")
        .replace(Regex("""(?i)<(br|p|div|li|tr|h[1-6])\b[^>]*>"""), "\n")
        .replace(Regex("""<[^>]+>"""), " ")
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&amp;", "&")
        .replace(Regex("""[ \t]+"""), " ")
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()
    return stripped.take(maxChars)
}

internal sealed class FetchToolResult {
    data class Ok(val url: String, val text: String, val fromCache: Boolean) : FetchToolResult()
    data class Error(val reason: String) : FetchToolResult()
}

// Lightweight HTTPS webpage Fetch client (zero headless browser bloat, 24h auto-expiring cache).
internal class SafeWebFetchClient(
    private val cache: McpOnDemandCache? = null,
    private val client: OkHttpClient = defaultFetchClient()
) {
    fun fetch(rawUrl: String): FetchToolResult {
        val cleanUrl = rawUrl.trim()
        if (!isSafePublicFetchUrl(cleanUrl)) return FetchToolResult.Error("blocked_or_invalid_url")
        cache?.get("fetch", cleanUrl)?.let { cached ->
            return FetchToolResult.Ok(cleanUrl, cached, fromCache = true)
        }
        return try {
            val host = URI(cleanUrl).host ?: return FetchToolResult.Error("invalid_host")
            val resolved = InetAddress.getAllByName(host)
            if (resolved.isEmpty() || resolved.any { !isPublicResolvedAddress(it) }) {
                return FetchToolResult.Error("blocked_private_address")
            }
            // Pin the validated DNS resolution to prevent DNS rebinding TOCTOU.
            val pinnedClient = client.newBuilder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        if (hostname.equals(host, ignoreCase = true)) resolved.toList()
                        else Dns.SYSTEM.lookup(hostname)
                })
                .build()
            val req = Request.Builder()
                .url(cleanUrl)
                .header("Accept", "text/markdown, text/plain, text/html;q=0.9")
                .header("User-Agent", "Freedive-Android-Fetch/1.0")
                .get()
                .build()
            pinnedClient.newCall(req).execute().use { res ->
                if (res.code !in 200..299) return@use FetchToolResult.Error("http_${res.code}")
                val contentType = res.header("Content-Type").orEmpty().lowercase()
                if (contentType.isNotEmpty() && !contentType.contains("text") && !contentType.contains("json") &&
                    !contentType.contains("xml")
                ) {
                    return@use FetchToolResult.Error("unsupported_content_type")
                }
                val bytes = res.body.byteStream().boundedBytes(MAX_FETCH_HTML_BYTES)
                    ?: return@use FetchToolResult.Error("response_too_large")
                val raw = bytes.decodeToString(throwOnInvalidSequence = false)
                val looksHtml = contentType.contains("html") ||
                    (contentType.isEmpty() && raw.trimStart().let {
                        it.startsWith("<!doctype html", ignoreCase = true) ||
                            it.startsWith("<html", ignoreCase = true)
                    })
                val clean = if (looksHtml) htmlToCleanText(raw) else raw.trim().take(MAX_FETCH_TEXT_CHARS)
                if (clean.isNotEmpty()) cache?.put("fetch", cleanUrl, clean)
                FetchToolResult.Ok(cleanUrl, clean, fromCache = false)
            }
        } catch (_: Exception) {
            FetchToolResult.Error("fetch_failed")
        }
    }
}

private fun defaultFetchClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(12, TimeUnit.SECONDS)
    .callTimeout(15, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

private val httpsUrlInText = Regex("""https://[^\s<>"')]+""", RegexOption.IGNORE_CASE)
private val rememberSavePattern = Regex(
    """^(?:please\s+)?(?:remember(?:\s+that)?|note\s*[:\-]|save\s+(?:this\s+)?note\s*[:\-]?|মনে\s*রাখো|মনে\s*রাখবেন|নোট\s*[:\-]|记住)\s+(.+)$""",
    RegexOption.IGNORE_CASE
)

internal fun extractFirstHttpsUrl(goal: String): String? {
    val raw = httpsUrlInText.find(goal)?.value ?: return null
    val cleaned = raw.trimEnd('.', ',', ';', ')', ']')
    return cleaned.takeIf { isSafePublicFetchUrl(it) }
}

internal fun extractMemorySave(goal: String): Pair<String, String>? {
    val match = rememberSavePattern.matchEntire(goal.trim()) ?: return null
    val note = match.groupValues[1].trim()
    if (note.isEmpty() || note.length > MAX_MEMORY_NOTE_CHARS) return null
    val key = note.lowercase()
        .replace(Regex("""[^\p{L}\p{N}]+"""), "_")
        .trim('_')
        .take(32)
        .ifEmpty { "note" }
    return key to note
}


// Known hosted presets: only these read-only tools may run automatically from chat,
// with the argument shape each server actually requires (not a generic {"query"}).
internal val presetToolAllowlist: Map<McpConnectorPreset, List<String>> = mapOf(
    McpConnectorPreset.CONTEXT7 to listOf("resolve-library-id", "query-docs"),
    McpConnectorPreset.EXA to listOf("web_search_exa", "web_fetch_exa"),
    McpConnectorPreset.TAVILY to listOf("tavily-search", "tavily-extract", "tavily_search", "tavily_extract"),
    // Notion read-only search only; page writes never run automatically.
    McpConnectorPreset.NOTION to listOf("notion-search", "notion-ai-search"),
    // Google Workspace read-only search only; send/modify/delete never auto-run.
    McpConnectorPreset.GOOGLE_WORKSPACE to listOf("search_threads")
)

internal fun extractLibraryName(goal: String): String {
    val cleaned = goal.trim()
        .replace(Regex("""^(?:how (?:to|do i)|please|explain|docs? for|documentation for|কিভাবে|ব্যাখ্যা করো)\s+""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\b(?:in|with|using|for)\b.*$""", RegexOption.IGNORE_CASE), "")
        .trim(' ', '?', '.')
    return cleaned.split(Regex("""\s+""")).take(3).joinToString(" ").ifBlank { goal.trim().take(60) }
}

internal fun selectRemoteTool(preset: McpConnectorPreset, manifestTools: List<String>): String? {
    val allowed = presetToolAllowlist[preset]
    // query-docs needs a libraryId from resolve-library-id; never call it alone.
    if (preset == McpConnectorPreset.CONTEXT7) {
        return "resolve-library-id".takeIf { it in manifestTools }
    }
    if (allowed != null) return allowed.firstOrNull { it in manifestTools }
    return manifestTools.firstOrNull { isSafeReadOnlyRemoteTool(it) }
}

internal fun buildRemoteArguments(preset: McpConnectorPreset, toolName: String, goal: String): JSONObject {
    val query = goal.trim().take(200)
    return when {
        preset == McpConnectorPreset.EXA && toolName == "web_search_exa" ->
            JSONObject().put("query", query).put("objective", query).put("numResults", 5)
        preset == McpConnectorPreset.TAVILY && toolName.startsWith("tavily") && toolName.contains("search") ->
            JSONObject().put("query", query).put("max_results", 5).put("search_depth", "basic")
        preset == McpConnectorPreset.CONTEXT7 && toolName == "resolve-library-id" ->
            JSONObject().put("query", query).put("libraryName", extractLibraryName(query))
        else -> JSONObject().put("query", query)
    }
}

private val context7LibraryIdRegex = Regex("""/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)?""")

internal fun extractContext7LibraryId(text: String): String? =
    context7LibraryIdRegex.find(text)?.value

// Runs only the on-demand MCP tools matched to the user's current chat goal.
// All outputs are returned strictly as untrusted read-only context data.
internal object McpChatContextRunner {
    private const val MAX_CHAT_FETCH_CHARS = 1_800
    private const val MAX_CHAT_REMOTE_PRESETS = 2
    private const val MAX_CHAT_REMOTE_CHARS = 1_200

    fun collectForChat(
        goal: String,
        backend: MobileMcpBackend? = null,
        skillLookup: ((String) -> List<String>)? = null,
        remoteClient: RemoteMcpClient? = null,
        cache: McpOnDemandCache? = null,
        memory: McpMemoryStore = McpSessionStore.memoryStore,
        thinking: SequentialThinkingTrace = McpSessionStore.thinkingTrace,
        fetcher: SafeWebFetchClient = McpSessionStore.fetchClient,
        connectedPresets: Set<McpConnectorPreset> = McpSessionStore.connectedPresetSet(),
        boundRepo: ChatRepoBinding? = null,
        githubClient: GitHubSyncClient? = null
    ): JSONObject? {
        val (tools, presets) = selectOnDemandMcpTools(goal, connectedPresets)
        val checkBoundRepo = boundRepo != null && boundRepo.isValid &&
            McpSessionStore.github.connected && isGitHubRepoQuestion(goal)
        if (tools.isEmpty() && presets.isEmpty() && !checkBoundRepo) return null

        val ctx = JSONObject()
        val queue = McpSessionStore.approvalQueue

        if (OnDemandMcpTool.MEMORY in tools) {
            extractMemorySave(goal)?.let { (key, note) ->
                val saved = memory.save(key, note)
                ctx.put("memorySaved", saved)
                if (saved) ctx.put("memorySavedKey", key)
                else ctx.put("memoryRejected", "Sensitive or invalid note not saved.")
                queue.recordActivity("chat_memory_save", if (saved) "Saved note key=$key" else "Rejected note")
            }
            val recalled = memory.recall(query = "", limit = 5)
            if (recalled.isNotEmpty()) {
                val arr = JSONArray()
                for ((k, v) in recalled) arr.put(JSONObject().put("key", k).put("note", v))
                ctx.put("memoryNotes", arr)
                queue.recordActivity("chat_memory_recall", "Loaded ${recalled.size} note(s)")
            }
        }

        if (OnDemandMcpTool.FETCH_URL in tools) {
            extractFirstHttpsUrl(goal)?.let { url ->
                when (val fetched = fetcher.fetch(url)) {
                    is FetchToolResult.Ok -> {
                        ctx.put(
                            "fetchedPage",
                            JSONObject()
                                .put("url", fetched.url)
                                .put("fromCache", fetched.fromCache)
                                .put("text", fetched.text.take(MAX_CHAT_FETCH_CHARS))
                        )
                        queue.recordActivity("chat_fetch_url", if (fetched.fromCache) "Cache hit" else "Fetched page")
                    }
                    is FetchToolResult.Error -> {
                        ctx.put("fetchError", fetched.reason)
                        queue.recordActivity("chat_fetch_url", "Blocked/failed: ${fetched.reason}")
                    }
                }
            }
        }

        if (OnDemandMcpTool.SEQUENTIAL_THINK in tools) {
            val plan = buildMobileTaskPlan(goal, emptyList())
            val trace = thinking.record("Analyzing chat goal: ${goal.take(120)}", nextNeeded = false, stepNumber = 1)
            val steps = JSONArray()
            for (step in plan.steps) steps.put(step.summary)
            ctx.put("thinkingSteps", steps)
            ctx.put("thoughtCount", trace.optInt("totalSteps"))
            queue.recordActivity("chat_think", "Recorded reasoning step")
        }

        if (OnDemandMcpTool.SKILLS in tools && skillLookup != null) {
            val skills = skillLookup(goal).take(3)
            if (skills.isNotEmpty()) {
                ctx.put("skills", JSONArray(skills))
                queue.recordActivity("chat_skills", "Loaded ${skills.size} skill hint(s)")
            }
        }

        if (OnDemandMcpTool.DEVICE_STATUS in tools && backend != null) {
            val st = backend.deviceStatus()
            ctx.put(
                "deviceStatus",
                JSONObject()
                    .put("batteryPercent", st.batteryPercent)
                    .put("charging", st.charging)
                    .put("online", st.online)
                    .put("screenInteractive", st.screenInteractive)
            )
            queue.recordActivity("chat_device_status", "Read phone status")
        }

        if (presets.isNotEmpty()) {
            val remoteResults = JSONArray()
            if (McpConnectorPreset.GITHUB in presets) {
                val gh = McpSessionStore.github
                val allowedRepo = boundRepo?.ownerRepo
                if (gh.connected && gh.snapshot != null &&
                    (allowedRepo == null || gh.ownerRepo.equals(allowedRepo, ignoreCase = true))
                ) {
                    val snap = gh.snapshot
                    remoteResults.put(
                        JSONObject()
                            .put("connector", "GitHub")
                            .put("repo", gh.ownerRepo)
                            .put("latest", snap.commitSummary)
                            .put("ci", snap.ciSummary)
                            .apply { snap.latestReleaseTag?.let { put("release", it) } }
                    )
                }
            }
            if (remoteClient != null) {
                var called = 0
                for (preset in presets) {
                    if (preset == McpConnectorPreset.GITHUB || called >= MAX_CHAT_REMOTE_PRESETS) continue
                    // Offline presets already ran locally (skills search / page
                    // fetch above); they have no remote endpoint to call.
                    if (preset.availability == McpPresetAvailability.OFFLINE_READY) continue
                    val state = McpSessionStore.connector(preset) ?: continue
                    if (!state.connected || state.url.isBlank()) continue
                    val cachedTools = cache?.get("manifest", preset.name)
                        ?.lineSequence()
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        ?.toList()
                        .orEmpty()
                    val selectedTool = selectRemoteTool(preset, cachedTools) ?: continue
                    // Tavily always goes through the server proxy with
                    // no app-side key, even if an old in-memory state
                    // still carries a direct URL/token.
                    val callUrl = if (preset == McpConnectorPreset.TAVILY) {
                        presetConnectUrl(preset)
                    } else state.url
                    val callToken = if (preset == McpConnectorPreset.TAVILY) "" else state.token
                    var callRes = remoteClient.callTool(
                        url = callUrl,
                        token = callToken,
                        toolName = selectedTool,
                        arguments = buildRemoteArguments(preset, selectedTool, goal),
                        readOnlyOnly = true,
                        maxTextChars = MAX_CHAT_REMOTE_CHARS
                    )
                    // Context7 is two-step: resolve-library-id first, then query-docs.
                    if (preset == McpConnectorPreset.CONTEXT7 && callRes.ok &&
                        "query-docs" in cachedTools
                    ) {
                        extractContext7LibraryId(callRes.text)?.let { libraryId ->
                            val docs = remoteClient.callTool(
                                url = state.url,
                                token = state.token,
                                toolName = "query-docs",
                                arguments = JSONObject()
                                    .put("libraryId", libraryId)
                                    .put("query", goal.trim().take(200)),
                                readOnlyOnly = true,
                                maxTextChars = MAX_CHAT_REMOTE_CHARS
                            )
                            if (docs.ok && docs.text.isNotBlank()) callRes = docs
                        }
                    }
                    called++
                    if (callRes.ok && callRes.text.isNotBlank()) {
                        remoteResults.put(
                            JSONObject()
                                .put("connector", preset.title)
                                .put("tool", selectedTool)
                                .put("text", callRes.text)
                        )
                        queue.recordActivity("chat_remote_mcp", "${preset.title}: $selectedTool ok")
                    } else {
                        queue.recordActivity("chat_remote_mcp", "${preset.title}: ${callRes.error ?: "empty"}")
                    }
                }
            }
            if (remoteResults.length() > 0) ctx.put("remoteResults", remoteResults)
        }

        if (checkBoundRepo && githubClient != null) {
            val ghToken = McpSessionStore.github.token
            val repoObj = JSONObject()
                .put("ownerRepo", boundRepo.ownerRepo)
                .put("branch", boundRepo.branch)
            val files = githubClient.listRepoFiles(ghToken, boundRepo.ownerRepo, boundRepo.branch)
            if (files.isNotEmpty()) {
                repoObj.put("files", JSONArray(files))
            }
            extractRepoPathCandidate(goal)?.let { path ->
                githubClient.readRepoFile(ghToken, boundRepo.ownerRepo, boundRepo.branch, path)?.let { file ->
                    repoObj.put(
                        "file",
                        JSONObject()
                            .put("path", file.path)
                            .put("content", file.content.take(MAX_GITHUB_READ_CHARS))
                    )
                }
            }
            ctx.put("githubRepo", repoObj)
            queue.recordActivity("chat_github_read", "Read ${boundRepo.ownerRepo} (${boundRepo.branch})")
        }

        return if (ctx.length() > 0) ctx else null
    }
}
