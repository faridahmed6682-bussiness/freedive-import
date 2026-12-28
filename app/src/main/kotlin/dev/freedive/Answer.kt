package dev.freedive

internal const val ANSWER_LIMIT = 480
internal const val CHAT_ANSWER_LIMIT = 6000
internal const val CHAT_MAX_LINES = 200
internal const val CHAT_CONTEXT_REPLY_LIMIT = 1800

internal val privateAnswer = Regex("""@|://|\bwww\.|\p{N}(?:[ .()\-]*\p{N}){5}""", RegexOption.IGNORE_CASE)

private val chatEmailAddress = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
private val chatSecretPattern = Regex(
    """(?:sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|gh[pousr]_[A-Za-z0-9]{20,}|""" +
        """github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{16}|""" +
        """Bearer\s+[A-Za-z0-9._\-]{16,}|-----BEGIN [A-Z ]*PRIVATE KEY-----)"""
)
private val chatCredentialDisclosure = Regex(
    """\b(?:password|passcode|passphrase|otp|cvv|cvc|seed[ _]?phrase|backup[ _]?code|""" +
        """private[ _]?key|security[ _]?code|recovery[ _]?code|secret[ _]?key)\s*[:=]\s*["']?[^\s"'`,;]{3,}""",
    RegexOption.IGNORE_CASE
)
private val chatBareDigitRun = Regex("""(?<![#xXa-fA-F\p{N}])\p{N}(?:[ .()\-]*\p{N}){5,}(?![a-fA-F\p{N}])""")

internal fun validAnswerText(text: String): Boolean {
    if (text.length !in 1..ANSWER_LIMIT || text != text.trim() || text.count { it == '\n' } > 3) return false
    val line = text.replace('\n', ' ')
    return line.isVisibleValue(ANSWER_LIMIT) && safeReplyText(line)
}

internal fun validChatReplyText(text: String): Boolean {
    if (text.length !in 1..CHAT_ANSWER_LIMIT || text != text.trim() || text.count { it == '\n' } > CHAT_MAX_LINES) {
        return false
    }
    val visible = text.replace('\n', ' ').replace('\t', ' ')
    if (!visible.isVisibleValue(CHAT_ANSWER_LIMIT)) return false
    val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).replace('\u2010', '-')
    return !chatEmailAddress.containsMatchIn(normalized) &&
        !chatSecretPattern.containsMatchIn(normalized) &&
        !chatCredentialDisclosure.containsMatchIn(normalized) &&
        !chatBareDigitRun.containsMatchIn(normalized)
}

internal fun isValidAnswer(action: AgentAction.Answer, screen: AgentScreen?): Boolean {
    if (!validAnswerText(action.text) || screen?.source?.requiresPerson() == true) return false
    val anchor = action.anchor ?: return true
    val row = screen?.item(anchor) ?: return false
    val target = row.target
    return target.available && !target.editor && target.label == row.label &&
        target.right > target.left && target.bottom > target.top
}

internal fun isValidChatAnswer(action: AgentAction.Answer): Boolean =
    action.anchor == null && validChatReplyText(action.text)

internal fun truncateChatContext(text: String, limit: Int = CHAT_CONTEXT_REPLY_LIMIT): String {
    if (text.length <= limit) return text
    var end = (limit - 1).coerceAtLeast(0)
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
    return text.substring(0, end).trimEnd() + "…"
}
