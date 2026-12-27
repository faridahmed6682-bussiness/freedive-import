package dev.freedive

/**
 * Deterministic prompt-history compressor for long multi-step tasks.
 * Keeps the most recent steps verbatim while summarizing older steps into a
 * short bounded string with zero extra LLM calls and negligible RAM usage.
 */
internal data class CompactHistory(
    val recent: List<String>,
    val earlierSummary: String?
)

internal object AgentContextSummary {
    const val DEFAULT_RECENT_STEPS = 4
    const val DEFAULT_SUMMARY_MAX_CHARS = 420
    const val ENTRY_MAX_CHARS = 72
    const val TOTAL_HISTORY_BUDGET_CHARS = 1200

    private val whitespace = Regex("""\s+""")

    fun compact(
        history: List<String>,
        recentLimit: Int = DEFAULT_RECENT_STEPS,
        summaryMaxChars: Int = DEFAULT_SUMMARY_MAX_CHARS
    ): CompactHistory {
        val cleaned = history.mapNotNull { entry ->
            entry.replace(whitespace, " ").trim().takeIf { it.isNotEmpty() }
        }
        if (cleaned.isEmpty()) return CompactHistory(emptyList(), null)

        val safeRecent = recentLimit.coerceAtLeast(1)
        val totalChars = cleaned.sumOf { it.length }
        if (cleaned.size <= safeRecent && totalChars <= TOTAL_HISTORY_BUDGET_CHARS) {
            return CompactHistory(cleaned, null)
        }

        val splitIndex = (cleaned.size - safeRecent).coerceAtLeast(0)
        val older = cleaned.subList(0, splitIndex)
        val recent = cleaned.subList(splitIndex, cleaned.size)
            .map { truncate(it, 200) }

        if (older.isEmpty()) return CompactHistory(recent, null)

        val pieces = ArrayList<String>()
        var used = 0
        val prefix = "Earlier (${older.size} steps): "
        // Keep the most recent older entries first when the summary cap is hit.
        for (item in older.asReversed()) {
            val short = truncate(item, ENTRY_MAX_CHARS)
            val addition = if (pieces.isEmpty()) short.length else short.length + 3
            if (prefix.length + used + addition > summaryMaxChars) break
            pieces.add(short)
            used += addition
        }
        pieces.reverse()
        val omitted = older.size - pieces.size
        val summary = buildString {
            append(prefix)
            if (omitted > 0) append("+").append(omitted).append(" earlier | ")
            append(pieces.joinToString(" | "))
        }.take(summaryMaxChars)
        return CompactHistory(recent, summary.takeIf { it.isNotBlank() })
    }

    private fun truncate(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take((maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
}
