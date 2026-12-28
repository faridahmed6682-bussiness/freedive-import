package dev.freedive

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit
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
    if (fetchKeywords.containsMatchIn(clean)) {
        tools.add(OnDemandMcpTool.FETCH_URL)
        for (p in listOf(McpConnectorPreset.OBSCURA, McpConnectorPreset.BRAVE_SEARCH, McpConnectorPreset.TAVILY, McpConnectorPreset.EXA)) {
            if (p in connectedPresets) presets.add(p)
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
    if ((clean.contains("gmail", true) || clean.contains("calendar", true) || clean.contains("drive", true)) &&
        McpConnectorPreset.GOOGLE_WORKSPACE in connectedPresets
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

internal fun isPublicResolvedAddress(address: InetAddress): Boolean =
    !address.isAnyLocalAddress &&
        !address.isLoopbackAddress &&
        !address.isLinkLocalAddress &&
        !address.isSiteLocalAddress &&
        !address.isMulticastAddress

// Strips scripts, styles, and tags into compact readable text/markdown-like output.
internal fun htmlToCleanText(raw: String, maxChars: Int = MAX_FETCH_TEXT_CHARS): String {
    val stripped = raw
        .replace(Regex("""(?is)<(script|style|noscript|svg|head)\b[^>]*>.*?</\1>"""), " ")
        .replace(Regex("""(?i)<(br|p|div|li|tr|h[1-6])\b[^>]*>"""), "\n")
        .replace(Regex("""<[^>]+>"""), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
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
            val req = Request.Builder()
                .url(cleanUrl)
                .header("Accept", "text/markdown, text/plain, text/html;q=0.9")
                .header("User-Agent", "Freedive-Android-Fetch/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { res ->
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
                val clean = if (contentType.contains("html")) htmlToCleanText(raw) else raw.trim().take(MAX_FETCH_TEXT_CHARS)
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
