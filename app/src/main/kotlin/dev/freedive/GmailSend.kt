package dev.freedive

import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

// Gmail send from Text Chat. The model may only PROPOSE one email
// ({"gmailSend":{...}}); nothing is sent until the user approves the exact
// recipient, subject and full body in a dialog (ControlActivity). The
// recipient must be an address the user wrote in their own goal, so text
// injected through tool results or email content cannot choose a recipient.
// Sending uses the Gmail REST API with the memory-only Google access token
// (gmail.send scope); no key or secret ships in the APK.

internal const val GMAIL_SEND_URL =
    "https://gmail.googleapis.com/gmail/v1/users/me/messages/send"

private val emailRecipientRegex = Regex(
    """^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$"""
)

internal fun isValidEmailRecipient(raw: String): Boolean {
    val to = raw.trim()
    if (to != raw || to.length !in 3..254) return false
    if (to.any { it.isWhitespace() || it in ",;<>()[]\"\\" }) return false
    val local = to.substringBefore('@', "")
    if (local.isEmpty() || local.length > 64 || local.startsWith('.') || local.endsWith('.') || ".." in local) {
        return false
    }
    return emailRecipientRegex.matches(to)
}

private val emailSendIntent = Regex(
    """\bsend\b[^.\n]{0,60}\b(?:email|mail|to)\b|""" +
        """\b(?:email|mail)\s+\S+@\S+|""" +
        """ইমেইল\s*(?:পাঠা|কর)|(?:পাঠিয়ে|পাঠিয়ে)\s*দাও|মেইল\s*পাঠা""",
    RegexOption.IGNORE_CASE
)

private val emailSendNegation = Regex(
    """\b(?:don['’]t|do not|never|not)\b[^.\n]{0,30}\b(?:send|email|mail)\b|""" +
        """\bhow (?:do|can|to)\b[^.\n]{0,40}\b(?:send|email)\b|পাঠিও না|পাঠাবেন না""",
    RegexOption.IGNORE_CASE
)

// Deterministic gate: the user's own words must ask to send an email.
internal fun hasExplicitEmailSendIntent(goal: String): Boolean =
    emailSendIntent.containsMatchIn(goal) && !emailSendNegation.containsMatchIn(goal)

// Returns a refusal reason, or null when the proposal may be shown for approval.
internal fun validateGmailSendProposal(
    proposal: AgentAction.EmailSend,
    userGoal: String
): String? {
    if (!hasExplicitEmailSendIntent(userGoal)) return "no_send_intent"
    if (!isValidEmailRecipient(proposal.to)) return "invalid_recipient"
    // The user must have written this exact address themselves, as a whole
    // address (not as a substring of a longer/different address).
    val recipientInGoal = Regex(
        """(?<![A-Za-z0-9.!#$%&'*+/=?^_`{|}~@-])${Regex.escape(proposal.to)}(?![A-Za-z0-9-])(?!\.[A-Za-z0-9])""",
        RegexOption.IGNORE_CASE
    )
    if (!recipientInGoal.containsMatchIn(userGoal)) return "recipient_not_in_goal"
    if (!validDraftPart(proposal.subject, subject = true)) return "invalid_subject"
    if (!validDraftPart(proposal.body, subject = false)) return "invalid_body"
    if (containsGitHubSecretLeak(proposal.subject) || containsGitHubSecretLeak(proposal.body)) {
        return "secret_detected"
    }
    return null
}

private fun encodeSubjectHeader(subject: String): String {
    if (subject.all { it.code in 32..126 }) return subject
    // RFC 2047 encoded-words, each <= 75 chars: chunk on character
    // boundaries so no UTF-8 sequence is split.
    val words = mutableListOf<String>()
    var chunk = StringBuilder()
    var chunkBytes = 0
    // Chunk by code point so surrogate pairs (emoji) are never split and
    // their real UTF-8 byte length is counted.
    for (cp in subject.codePoints().toArray()) {
        val s = String(Character.toChars(cp))
        val n = s.toByteArray(Charsets.UTF_8).size
        if (chunkBytes + n > 45 && chunk.isNotEmpty()) {
            words.add(chunk.toString())
            chunk = StringBuilder()
            chunkBytes = 0
        }
        chunk.append(s)
        chunkBytes += n
    }
    if (chunk.isNotEmpty()) words.add(chunk.toString())
    return words.joinToString("\r\n ") {
        "=?UTF-8?B?${Base64.getEncoder().encodeToString(it.toByteArray(Charsets.UTF_8))}?="
    }
}

// RFC 5322 message. Header injection is impossible here: the recipient is
// regex-validated and the subject is single-line (validDraftPart) and
// RFC 2047-encoded when non-ASCII. Body is base64 (76-char lines), so no
// line-length or encoding edge can corrupt it.
internal fun buildRawEmail(to: String, subject: String, body: String): String =
    "To: $to\r\n" +
        "Subject: ${encodeSubjectHeader(subject)}\r\n" +
        "MIME-Version: 1.0\r\n" +
        "Content-Type: text/plain; charset=UTF-8\r\n" +
        "Content-Transfer-Encoding: base64\r\n" +
        "\r\n" +
        Base64.getMimeEncoder(76, "\r\n".toByteArray(Charsets.US_ASCII))
            .encodeToString(body.replace("\r\n", "\n").toByteArray(Charsets.UTF_8))

internal fun gmailRawBase64Url(to: String, subject: String, body: String): String =
    Base64.getUrlEncoder().withoutPadding()
        .encodeToString(buildRawEmail(to, subject, body).toByteArray(Charsets.UTF_8))

internal sealed class GmailSendResult {
    data class Ok(val messageId: String) : GmailSendResult()
    data class Error(val reason: String) : GmailSendResult()
}

internal class GmailSendClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) {
    // Call only after explicit user approval of this exact proposal.
    fun send(accessToken: String, proposal: AgentAction.EmailSend): GmailSendResult {
        if (accessToken.isBlank()) return GmailSendResult.Error("not_connected")
        if (!isValidEmailRecipient(proposal.to)) return GmailSendResult.Error("invalid_recipient")
        if (!validDraftPart(proposal.subject, subject = true) || !validDraftPart(proposal.body, subject = false)) {
            return GmailSendResult.Error("invalid_content")
        }
        if (containsGitHubSecretLeak(proposal.subject) || containsGitHubSecretLeak(proposal.body)) {
            return GmailSendResult.Error("secret_detected")
        }
        val payload = JSONObject()
            .put("raw", gmailRawBase64Url(proposal.to, proposal.subject, proposal.body))
            .toString()
        val req = Request.Builder()
            .url(GMAIL_SEND_URL)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { res ->
                val text = res.body.byteStream().boundedBytes(16_384)
                    ?.decodeToString(throwOnInvalidSequence = false).orEmpty()
                when (res.code) {
                    in 200..299 -> GmailSendResult.Ok(jsonStringField(text, "id").orEmpty())
                    401 -> GmailSendResult.Error("unauthorized_reconnect_google")
                    403 -> GmailSendResult.Error("forbidden_check_gmail_api_and_scope")
                    429 -> GmailSendResult.Error("rate_limited")
                    else -> GmailSendResult.Error("http_${res.code}")
                }
            }
        } catch (_: Exception) {
            GmailSendResult.Error("network")
        }
    }
}
