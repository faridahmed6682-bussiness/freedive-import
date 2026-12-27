package dev.freedive

internal const val MAX_BULK_API_KEYS = 50
internal const val MAX_API_KEY_LENGTH = 4096
internal const val API_KEY_RATE_LIMIT_COOLDOWN_MS = 60_000L
internal const val API_KEY_QUOTA_COOLDOWN_MS = 300_000L

private val bulkKeyDelimiter = Regex("""[\s,;]+""")

internal sealed class ApiKeyParseResult {
    data object Empty : ApiKeyParseResult()
    data class Valid(val pool: ApiKeyPool) : ApiKeyParseResult()
    data object TooMany : ApiKeyParseResult()
    data object InvalidKey : ApiKeyParseResult()
}

internal fun isValidApiKey(key: String): Boolean =
    key.length in 1..MAX_API_KEY_LENGTH && key.all { it in '!'..'~' }

internal fun parseBulkApiKeys(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    val unique = LinkedHashSet<String>()
    for (part in raw.split(bulkKeyDelimiter)) {
        val candidate = part.trim()
        if (candidate.isNotEmpty()) unique.add(candidate)
    }
    return unique.toList()
}

internal fun parseApiKeyPool(raw: String, clockMs: () -> Long = System::currentTimeMillis): ApiKeyParseResult {
    val keys = parseBulkApiKeys(raw)
    if (keys.isEmpty()) return ApiKeyParseResult.Empty
    if (keys.size > MAX_BULK_API_KEYS) return ApiKeyParseResult.TooMany
    if (keys.any { !isValidApiKey(it) }) return ApiKeyParseResult.InvalidKey
    return ApiKeyParseResult.Valid(ApiKeyPool(keys, clockMs))
}

// Holds session API keys in memory only and rotates across them on auth, quota, or rate-limit responses.
internal class ApiKeyPool(
    keys: List<String>,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val entries: List<String> = keys.toList().also {
        require(it.size in 1..MAX_BULK_API_KEYS && it.all(::isValidApiKey)) { "Invalid API key pool" }
    }
    private var nextIndex = 0
    private val rejected = mutableSetOf<String>()
    private val cooldownUntil = mutableMapOf<String, Long>()

    val size: Int get() = entries.size
    val primary: String get() = entries.first()

    fun joinLines(): String = entries.joinToString("\n")

    @Synchronized
    fun nextKey(excluded: Set<String> = emptySet()): String? {
        val now = clockMs()
        for (offset in entries.indices) {
            val idx = (nextIndex + offset) % entries.size
            val candidate = entries[idx]
            if (candidate in excluded || candidate in rejected) continue
            if ((cooldownUntil[candidate] ?: 0L) <= now) {
                nextIndex = (idx + 1) % entries.size
                return candidate
            }
        }
        if (excluded.isNotEmpty()) return null
        val earliestCooling = entries
            .filter { it !in rejected }
            .minByOrNull { cooldownUntil[it] ?: 0L }
        return earliestCooling ?: primary
    }

    @Synchronized
    fun recordSuccess(key: String) {
        cooldownUntil.remove(key)
        rejected.remove(key)
    }

    @Synchronized
    fun recordFailure(key: String, httpCode: Int) {
        when (httpCode) {
            401 -> {
                rejected.add(key)
                cooldownUntil.remove(key)
            }
            429 -> cooldownUntil[key] = clockMs() + API_KEY_RATE_LIMIT_COOLDOWN_MS
            402 -> cooldownUntil[key] = clockMs() + API_KEY_QUOTA_COOLDOWN_MS
        }
    }

    @Synchronized
    fun isRejected(key: String): Boolean = key in rejected

    @Synchronized
    fun isCooling(key: String): Boolean = (cooldownUntil[key] ?: 0L) > clockMs()

    override fun toString(): String = "ApiKeyPool(${entries.size} keys, redacted)"
}
