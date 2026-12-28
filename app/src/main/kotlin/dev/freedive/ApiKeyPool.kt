package dev.freedive

internal const val MAX_BULK_API_KEYS = 50
internal const val MAX_KEY_ATTEMPTS_PER_REQUEST = 10
internal const val MAX_API_KEY_LENGTH = 4096
internal const val MAX_ACCOUNT_LABEL_LENGTH = 120
internal const val API_KEY_RATE_LIMIT_COOLDOWN_MS = 60_000L
internal const val API_KEY_QUOTA_COOLDOWN_MS = 300_000L

private val bulkKeyDelimiter = Regex("""[\s,;]+""")

internal enum class ApiKeyHealth {
    UNKNOWN, ACTIVE, LIMITED, QUOTA, INVALID
}

internal data class ApiKeyHealthSummary(
    val total: Int,
    val active: Int,
    val limited: Int,
    val quota: Int,
    val invalid: Int,
    val unknown: Int
)

internal class AccountKeyGroup(
    label: String,
    keys: List<String>
) {
    val label: String = label.trim().take(MAX_ACCOUNT_LABEL_LENGTH)
    val keys: List<String> = keys.filter(::isValidApiKey).distinct()

    override fun toString(): String = "AccountKeyGroup(${this.label.ifBlank { "default" }}, ${keys.size} keys, redacted)"
}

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

// Interleaves keys across accounts by slot:
// G1#1, G2#1, ..., Gn#1, G1#2, G2#2, ..., Gn#2, followed by any ungrouped keys.
internal fun interleaveAccountKeys(
    groups: List<AccountKeyGroup>,
    extraKeys: List<String> = emptyList()
): List<String> {
    val result = LinkedHashSet<String>()
    val maxSlots = groups.maxOfOrNull { it.keys.size } ?: 0
    for (slot in 0 until maxSlots) {
        for (group in groups) {
            if (slot < group.keys.size) {
                result.add(group.keys[slot])
            }
        }
    }
    for (key in extraKeys) {
        if (isValidApiKey(key)) result.add(key)
    }
    return result.toList()
}

internal fun parseApiKeyPool(raw: String, clockMs: () -> Long = System::currentTimeMillis): ApiKeyParseResult {
    val keys = parseBulkApiKeys(raw)
    if (keys.isEmpty()) return ApiKeyParseResult.Empty
    if (keys.size > MAX_BULK_API_KEYS) return ApiKeyParseResult.TooMany
    if (keys.any { !isValidApiKey(it) }) return ApiKeyParseResult.InvalidKey
    return ApiKeyParseResult.Valid(ApiKeyPool(keys, clockMs))
}

// Holds provider API keys and rotates across them, prioritizing verified active keys.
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
    private val modelCooldownUntil = mutableMapOf<Pair<String, String>, Long>()
    private val health = mutableMapOf<String, ApiKeyHealth>()

    val size: Int get() = entries.size
    val primary: String get() = entries.first()

    fun joinLines(): String = entries.joinToString("\n")
    fun allKeys(): List<String> = entries.toList()

    private fun coolingAt(key: String, model: String, now: Long): Boolean {
        if ((cooldownUntil[key] ?: 0L) > now) return true
        return model.isNotEmpty() && (modelCooldownUntil[key to model] ?: 0L) > now
    }

    @Synchronized
    fun nextKey(excluded: Set<String> = emptySet(), model: String = ""): String? {
        val now = clockMs()
        // Pass 1: strictly prefer keys already verified ACTIVE.
        for (offset in entries.indices) {
            val idx = (nextIndex + offset) % entries.size
            val candidate = entries[idx]
            if (candidate in excluded || candidate in rejected) continue
            if (health[candidate] == ApiKeyHealth.ACTIVE && !coolingAt(candidate, model, now)) {
                nextIndex = (idx + 1) % entries.size
                return candidate
            }
        }
        // Pass 2: allow unverified (or recovered non-rejected) keys if no ACTIVE key is ready.
        for (offset in entries.indices) {
            val idx = (nextIndex + offset) % entries.size
            val candidate = entries[idx]
            if (candidate in excluded || candidate in rejected) continue
            if (!coolingAt(candidate, model, now)) {
                nextIndex = (idx + 1) % entries.size
                return candidate
            }
        }
        if (excluded.isNotEmpty()) return null
        val earliestCooling = entries
            .filter { it !in rejected }
            .minByOrNull {
                maxOf(
                    cooldownUntil[it] ?: 0L,
                    if (model.isNotEmpty()) modelCooldownUntil[it to model] ?: 0L else 0L
                )
            }
        return earliestCooling ?: primary
    }

    @Synchronized
    fun recordSuccess(key: String, model: String = "") {
        cooldownUntil.remove(key)
        rejected.remove(key)
        health[key] = ApiKeyHealth.ACTIVE
        if (model.isNotEmpty()) modelCooldownUntil.remove(key to model)
    }

    @Synchronized
    fun recordInvalidKey(key: String) {
        rejected.add(key)
        cooldownUntil.remove(key)
        modelCooldownUntil.keys.removeAll { it.first == key }
        health[key] = ApiKeyHealth.INVALID
    }

    @Synchronized
    fun recordFailure(key: String, httpCode: Int, model: String = "") {
        when (httpCode) {
            401 -> recordInvalidKey(key)
            429 -> {
                val until = clockMs() + API_KEY_RATE_LIMIT_COOLDOWN_MS
                if (model.isNotEmpty()) modelCooldownUntil[key to model] = until
                else cooldownUntil[key] = until
                health[key] = ApiKeyHealth.LIMITED
            }
            402 -> {
                cooldownUntil[key] = clockMs() + API_KEY_QUOTA_COOLDOWN_MS
                health[key] = ApiKeyHealth.QUOTA
            }
        }
    }

    @Synchronized
    fun recordHealth(key: String, status: ApiKeyHealth) {
        if (key !in entries) return
        when (status) {
            ApiKeyHealth.ACTIVE -> recordSuccess(key)
            ApiKeyHealth.INVALID -> recordInvalidKey(key)
            ApiKeyHealth.LIMITED -> recordFailure(key, 429)
            ApiKeyHealth.QUOTA -> recordFailure(key, 402)
            ApiKeyHealth.UNKNOWN -> if (health[key] == null) health[key] = ApiKeyHealth.UNKNOWN
        }
    }

    @Synchronized
    fun healthOf(key: String): ApiKeyHealth {
        if (key in rejected) return ApiKeyHealth.INVALID
        val now = clockMs()
        val stored = health[key] ?: ApiKeyHealth.UNKNOWN
        if ((stored == ApiKeyHealth.LIMITED || stored == ApiKeyHealth.QUOTA) &&
            (cooldownUntil[key] ?: 0L) <= now
        ) {
            return ApiKeyHealth.UNKNOWN
        }
        return stored
    }

    @Synchronized
    fun healthSummary(): ApiKeyHealthSummary {
        var active = 0
        var limited = 0
        var quota = 0
        var invalid = 0
        var unknown = 0
        for (key in entries) {
            when (healthOf(key)) {
                ApiKeyHealth.ACTIVE -> active++
                ApiKeyHealth.LIMITED -> limited++
                ApiKeyHealth.QUOTA -> quota++
                ApiKeyHealth.INVALID -> invalid++
                ApiKeyHealth.UNKNOWN -> unknown++
            }
        }
        return ApiKeyHealthSummary(entries.size, active, limited, quota, invalid, unknown)
    }

    @Synchronized
    fun isRejected(key: String): Boolean = key in rejected

    @Synchronized
    fun isCooling(key: String, model: String = ""): Boolean = coolingAt(key, model, clockMs())

    override fun toString(): String = "ApiKeyPool(${entries.size} keys, redacted)"
}
