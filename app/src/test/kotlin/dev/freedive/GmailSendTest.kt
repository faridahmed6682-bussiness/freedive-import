package dev.freedive

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GmailSendTest {
    private val proposal = AgentAction.EmailSend(
        to = "friend@example.com",
        subject = "Hello",
        body = "Hi there,\nSee you tomorrow."
    )
    private val goal = "send an email to friend@example.com saying hello"

    @Test fun validProposalPasses() {
        assertNull(validateGmailSendProposal(proposal, goal))
    }

    @Test fun recipientMustBeWrittenByUser() {
        assertEquals(
            "recipient_not_in_goal",
            validateGmailSendProposal(proposal, "send an email to someone saying hello")
        )
        assertEquals(
            "recipient_not_in_goal",
            validateGmailSendProposal(
                proposal.copy(to = "other@example.com"), goal
            )
        )
    }

    @Test fun explicitSendIntentRequired() {
        assertTrue(hasExplicitEmailSendIntent(goal))
        assertTrue(hasExplicitEmailSendIntent("friend@example.com-এ ইমেইল পাঠাও"))
        assertFalse(hasExplicitEmailSendIntent("what did friend@example.com email me?"))
        assertEquals(
            "no_send_intent",
            validateGmailSendProposal(proposal, "draft an email to friend@example.com")
        )
    }

    @Test fun trailingSentencePeriodAndNegation() {
        assertNull(
            validateGmailSendProposal(proposal, "send an email to friend@example.com.")
        )
        assertEquals(
            "recipient_not_in_goal",
            validateGmailSendProposal(proposal, "send an email to friend@example.com.evil.com")
        )
        assertFalse(hasExplicitEmailSendIntent("don’t send an email to friend@example.com"))
    }

    @Test fun emojiSubjectSurvivesEncoding() {
        val subject = "a".repeat(44) + "😀" + "b".repeat(20)
        val raw = buildRawEmail("friend@example.com", subject, "Body")
        val header = raw.substringBefore("\r\nMIME-Version")
        assertFalse(header.contains("?=") && header.contains("/?="))
        for (line in header.lines()) {
            assertTrue(line.length <= 998)
            val word = line.trim()
            if (word.startsWith("=?UTF-8?B?")) assertTrue(word.length <= 75)
        }
        val decoded = header.lines()
            .map { it.removePrefix("Subject:").trim() }
            .filter { it.startsWith("=?UTF-8?B?") }
            .joinToString("") {
                String(
                    Base64.getDecoder().decode(it.removePrefix("=?UTF-8?B?").removeSuffix("?=")),
                    Charsets.UTF_8
                )
            }
        assertEquals(subject, decoded)
    }

    @Test fun recipientValidationRejectsInjection() {
        assertTrue(isValidEmailRecipient("a.b+tag@example.co.uk"))
        assertFalse(isValidEmailRecipient("a@example.com, b@example.com"))
        assertFalse(isValidEmailRecipient("a@example.com\nBcc: b@example.com"))
        assertFalse(isValidEmailRecipient("not-an-address"))
        assertFalse(isValidEmailRecipient("a@localhost"))
    }

    @Test fun rawEmailHasNoHeaderInjectionAndEncodesSubject() {
        val raw = buildRawEmail("friend@example.com", "হ্যালো", "Body line")
        assertTrue(raw.startsWith("To: friend@example.com\r\nSubject: =?UTF-8?B?"))
        assertTrue(raw.contains("Content-Transfer-Encoding: base64"))
        val bodyPart = raw.substringAfter("\r\n\r\n").replace("\r\n", "")
        assertEquals("Body line", String(Base64.getDecoder().decode(bodyPart), Charsets.UTF_8))
        val decoded = String(
            Base64.getUrlDecoder().decode(
                gmailRawBase64Url("friend@example.com", "Hi", "Body")
            ),
            Charsets.UTF_8
        )
        assertTrue(decoded.contains("Subject: Hi"))
    }

    @Test fun parserAcceptsOnlyStrictGmailSend() {
        val action = parseAgentAction(
            """{"gmailSend":{"to":"friend@example.com","subject":"Hi","body":"Hello there"}}""",
            chatOnly = true
        )
        assertEquals(
            AgentAction.EmailSend("friend@example.com", "Hi", "Hello there"),
            action
        )
    }

    @Test(expected = Exception::class)
    fun parserRejectsExtraFields() {
        parseAgentAction(
            """{"gmailSend":{"to":"friend@example.com","subject":"Hi","body":"Hello","bcc":"x@example.com"}}""",
            chatOnly = true
        )
    }

    @Test(expected = Exception::class)
    fun parserRejectsGmailSendOutsideChat() {
        parseAgentAction(
            """{"gmailSend":{"to":"friend@example.com","subject":"Hi","body":"Hello there"}}""",
            chatOnly = false
        )
    }

    @Test fun connectScopeStaysReadOnlyAndSendIsSeparate() {
        assertTrue(GOOGLE_OAUTH_SCOPES.all { it.endsWith(".readonly") })
        assertFalse(GOOGLE_OAUTH_SCOPES.any { it.contains("send") })
        assertTrue(GOOGLE_SEND_SCOPE.endsWith("gmail.send"))
    }

    @Test fun sendIntentTurnSkipsGoogleSearchPreset() {
        val (_, presets) = selectOnDemandMcpTools(
            "send an email to friend@example.com about gmail",
            setOf(McpConnectorPreset.GOOGLE_WORKSPACE)
        )
        assertFalse(McpConnectorPreset.GOOGLE_WORKSPACE in presets)
    }
}
