package dev.freedive

import android.content.Context
import androidx.core.content.edit
import java.util.Locale
import org.json.JSONObject

// Bundled DivePilot app hints. The asset holds a reviewed subset of the 5,938 source rules
// (core + Bangladesh packs and packages with deep coverage; see the asset header), never the
// whole set. Hints travel only as untrusted experience.skills data in the user JSON, at most
// five per turn, and only the rule text is sent: no uri, act or tier fields leave the phone.
internal data class BundledRule(
    val id: String,
    val pkg: String,
    val rule: String,
    val tags: List<String> = emptyList(),
    val label: String? = null
) {
    // Precomputed once at load so per-step selection stays a few set lookups.
    val tagTokens: List<Set<String>> by lazy { tags.map(BundledSkills::tokens) }
    val labelTokens: Set<String> by lazy { label?.let(BundledSkills::tokens).orEmpty() }
    val ruleTokens: Set<String> by lazy { BundledSkills.tokens(rule) }
}

internal object BundledSkills {
    private const val ASSET = "skills/bundled-skills.json"
    // Separate from pip_skills so clearing learned memory does not reset this choice.
    private const val PREFS = "bundled_skills"
    private const val KEY = "enabled"

    // Unsafe source rules stay out even if a future asset regeneration re-adds them:
    // bulk Add friend/Follow, gender/name-targeted friend search, permission Allow tap,
    // and accessibility/overlay permission guidance.
    private val excludedIds = setOf("sk_cur_585f3c32", "sk_5848010f", "sk_f5a88a43", "sk_fe2e97dc")
    private val permission = Regex(
        """\b(?:permission|accessibility|overlay|special access|device admin|install unknown|draw over|display over)\b""" +
            """|\btap\b[^.]{0,40}\ballow\b|\bgrant\b""",
        RegexOption.IGNORE_CASE
    )
    private val bulk = Regex(
        """\b(?:bulk|mass|every matching|all matching|handle every|each matching row|all rows|every row)\b""",
        RegexOption.IGNORE_CASE
    )
    private val stopWords = setOf(
        "the", "a", "an", "to", "in", "on", "of", "for", "and", "or", "please", "me", "my", "i",
        "করো", "করে", "দাও", "আমার", "একটা", "টা", "টি", "তে", "এ", "এর", "আর", "বা"
    )
    private val nonWord = Regex("""[^\p{L}\p{N}\p{M}]+""")

    @Volatile private var cached: List<BundledRule>? = null

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY, value) }
    }

    // Read-only offline skill search for on-device MCP tools.
    fun search(context: Context, goal: String, pkg: String? = null, limit: Int = 5): List<String> {
        if (limit <= 0 || !enabled(context)) return emptyList()
        return select(rules(context), goal, pkg, limit)
    }

    // Experience entries in the same {name, notes} shape as user-written PipSkills.
    fun hints(goal: String, pkg: String?, limit: Int): List<JSONObject> {
        if (limit <= 0) return emptyList()
        val service = ControlService.connected ?: return emptyList()
        if (!enabled(service)) return emptyList()
        return select(rules(service), goal, pkg, limit)
            .map { JSONObject().put("name", "Bundled app hint").put("notes", it) }
    }

    private fun rules(context: Context): List<BundledRule> {
        cached?.let { return it }
        val loaded = try {
            context.assets.open(ASSET).bufferedReader().use { parseBundledSkills(it.readText()) }
        } catch (_: Exception) {
            emptyList()
        }
        // Only cache a successful load, so a transient failure can retry next turn.
        if (loaded.isNotEmpty()) cached = loaded
        return loaded
    }

    internal fun tokens(text: String): Set<String> =
        text.lowercase(Locale.ROOT).split(nonWord).filter { it.length > 1 && it !in stopWords }.toSet()

    // Word overlap only, no embeddings. A known package sees its own rules plus universal
    // ones; without a package the goal alone must match strongly. App rules outrank universal.
    internal fun select(rules: List<BundledRule>, goal: String, pkg: String?, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val wanted = tokens(goal)
        if (wanted.isEmpty()) return emptyList()
        val minimum = if (pkg == null) 6 else 3
        return rules.asSequence()
            // Source package names are not always cased like the installed app (bKash).
            .filter { pkg == null || it.pkg.equals(pkg, true) || it.pkg == "*" }
            .map { it to score(it, wanted) }
            .filter { it.second >= minimum }
            .sortedWith(compareByDescending<Pair<BundledRule, Int>> { it.second }
                .thenBy { it.first.pkg == "*" }
                .thenBy { it.first.rule.length }
                .thenBy { it.first.id })
            .mapNotNull { (rule, _) -> cleaned(rule) }
            .distinct()
            .take(limit.coerceAtMost(5))
            .toList()
    }

    private fun score(rule: BundledRule, wanted: Set<String>): Int {
        var total = 0
        for (tag in rule.tagTokens) if (tag.any { matches(it, wanted) }) total += 3
        total += 2 * rule.labelTokens.count { matches(it, wanted) }
        total += rule.ruleTokens.count { matches(it, wanted) }
        return total
    }

    // Exact token, or a shared prefix so Bengali suffixes and English plurals still match.
    private fun matches(token: String, wanted: Set<String>): Boolean {
        if (token in wanted) return true
        if (token.length < 4) return false
        return wanted.any { it.length >= 4 && (it.startsWith(token) || token.startsWith(it)) }
    }

    // Translate DivePilot wording into Freedive terms, then apply the same validity gate
    // as a user-written skill (length, privateControl, credential and link checks).
    internal fun cleaned(rule: BundledRule): String? {
        if (rule.id in excludedIds) return null
        val text = sanitize(rule.rule)
        if (text.isBlank() || permission.containsMatchIn(text) || bulk.containsMatchIn(text)) return null
        return text.takeIf { PipSkill("Bundled app hint", it).valid() }
    }

    internal fun sanitize(raw: String): String {
        var text = raw.trim()
        text = Regex("""(?i)\b(?:call|use|invoke)\s+(?:action\s*=\s*)?takeover\b""")
            .replace(text, "speak blocked and hand over to the user")
        text = Regex("""(?i)\baction\s*=\s*takeover\b""").replace(text, "speak blocked")
        text = Regex("""(?i)\btakeover\b""").replace(text, "hand over to the user")
        text = Regex("""\{in:[^}]+\}""").replace(text, "the matching row")
            .replace("(e#)", "")
            .replace(Regex("""(?i)\baccessibility element ids\b"""), "row ids")
            .replace(Regex("""(?i)\baccessibility ids\b"""), "row ids")
            .replace("e#", "row id")
            .replace("NO_CHANGE", "no change")
            .replace(Regex("""\s+"""), " ")
            .replace(" .", ".")
            .trim()
        if (text.firstOrNull()?.isLowerCase() == true && raw.trim().firstOrNull()?.isUpperCase() == true) {
            text = text.replaceFirstChar { it.uppercaseChar() }
        }
        return text
    }
}

// Minimal pure-Kotlin JSON reader for the bundled asset, so selection and parsing stay
// unit-testable on the JVM where org.json is only a stub.
internal fun parseBundledSkills(json: String): List<BundledRule> {
    val root = MiniJson(json).value() as? Map<*, *> ?: return emptyList()
    val rows = root["rules"] as? List<*> ?: return emptyList()
    return rows.mapNotNull { row ->
        val fields = row as? Map<*, *> ?: return@mapNotNull null
        val id = fields["id"] as? String ?: return@mapNotNull null
        val pkg = fields["pkg"] as? String ?: return@mapNotNull null
        val rule = fields["rule"] as? String ?: return@mapNotNull null
        if (pkg.isBlank() || rule.isBlank()) return@mapNotNull null
        val tags = (fields["tags"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        BundledRule(id, pkg, rule, tags, fields["label"] as? String)
    }
}

private class MiniJson(private val text: String) {
    private var at = 0

    fun value(): Any? {
        val result = read()
        skip()
        return if (at == text.length) result else null
    }

    private fun skip() {
        while (at < text.length && text[at].isWhitespace()) at++
    }

    private fun read(): Any? {
        skip()
        if (at >= text.length) return null
        return when (text[at]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> readNumber()
        }
    }

    private fun literal(word: String, result: Any?): Any? =
        if (text.startsWith(word, at)) {
            at += word.length
            result
        } else null

    private fun readObject(): Map<String, Any?> {
        val fields = LinkedHashMap<String, Any?>()
        at++
        skip()
        if (at < text.length && text[at] == '}') {
            at++
            return fields
        }
        while (at < text.length) {
            skip()
            val key = readString() ?: break
            skip()
            if (at >= text.length || text[at] != ':') break
            at++
            fields[key] = read()
            skip()
            if (at < text.length && text[at] == ',') {
                at++
                continue
            }
            if (at < text.length && text[at] == '}') at++
            break
        }
        return fields
    }

    private fun readArray(): List<Any?> {
        val items = mutableListOf<Any?>()
        at++
        skip()
        if (at < text.length && text[at] == ']') {
            at++
            return items
        }
        while (at < text.length) {
            items.add(read())
            skip()
            if (at < text.length && text[at] == ',') {
                at++
                continue
            }
            if (at < text.length && text[at] == ']') at++
            break
        }
        return items
    }

    private fun readString(): String? {
        if (at >= text.length || text[at] != '"') return null
        at++
        val out = StringBuilder()
        while (at < text.length) {
            val char = text[at++]
            when (char) {
                '"' -> return out.toString()
                '\\' -> {
                    if (at >= text.length) return null
                    when (val escaped = text[at++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (at + 4 > text.length) return null
                            val code = text.substring(at, at + 4).toIntOrNull(16) ?: return null
                            out.append(code.toChar())
                            at += 4
                        }
                        else -> return null
                    }
                }
                else -> out.append(char)
            }
        }
        return null
    }

    private fun readNumber(): Double? {
        val start = at
        while (at < text.length && text[at] in "-+0123456789.eE") at++
        return if (start == at) null else text.substring(start, at).toDoubleOrNull()
    }
}
