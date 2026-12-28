package dev.freedive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatReplyLimitTest {
    private val sampleComposeCode = buildString {
        appendLine("Here is a Compose screen example:")
        appendLine("```kotlin")
        appendLine("@Composable")
        appendLine("fun SampleScreen() {")
        appendLine("\tval accent = Color(0xFF6200EE)")
        appendLine("\tval hexNote = \"#123456\"")
        repeat(18) { i ->
            appendLine("\t// Line $i: layout spacing keeps touch targets readable and accessible.")
        }
        appendLine("}")
        append("```")
    }

    @Test fun overlayValidatorRemainsStrictlyCapped() {
        assertTrue(sampleComposeCode.length > ANSWER_LIMIT)
        assertFalse(validAnswerText(sampleComposeCode))
        assertFalse(validAnswerText("x".repeat(ANSWER_LIMIT + 1)))
        assertFalse(validAnswerText("a\nb\nc\nd\ne"))
    }

    @Test fun chatReplyValidatorAcceptsLongMultiLineAndFencedCode() {
        assertTrue(validChatReplyText(sampleComposeCode))
        assertTrue(validChatReplyText("a".repeat(CHAT_ANSWER_LIMIT)))
        assertTrue(validChatReplyText(List(CHAT_MAX_LINES + 1) { "line $it" }.joinToString("\n")))
        assertTrue(validChatReplyText("Use `<input type=\"email\">` for form validation and @Composable for UI."))
        assertTrue(isValidChatAnswer(AgentAction.Answer(sampleComposeCode)))
        assertFalse(isValidChatAnswer(AgentAction.Answer("Hi", anchor = 1)))
    }

    @Test fun chatReplyValidatorRejectsSecretsCredentialsOverflowAndControlChars() {
        val rejected = listOf(
            "",
            "   ",
            " leading",
            "trailing ",
            "x".repeat(CHAT_ANSWER_LIMIT + 1),
            List(CHAT_MAX_LINES + 2) { "line $it" }.joinToString("\n"),
            "hello\rworld",
            "hidden\u202etext",
            "null\u0000byte",
            "Contact me at joe@example.test",
            "Contact me at joe＠example.test",
            "Key is sk-1234567890abcdefghijklmnop",
            "Key is AIzaSyD1234567890abcdefghijk",
            "Token ghp_1234567890abcdefghijklmnop",
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abcdef",
            "-----BEGIN RSA PRIVATE KEY-----",
            "password: mySecretValue",
            "otp=1234",
            "Call 555-123-4567 now",
            "Code 123 456"
        )
        for (item in rejected) {
            assertFalse("Expected rejection for: ${item.take(40)}", validChatReplyText(item))
        }
    }

    @Test fun parseAgentActionEnforcesChatOnlyFlag() {
        val payload = JSONObject().put("answer", sampleComposeCode).toString()
        val parsed = parseAgentAction(payload, chatOnly = true)
        assertEquals(AgentAction.Answer(sampleComposeCode), parsed)
        assertTrue(runCatching { parseAgentAction(payload, chatOnly = false) }.isFailure)
        assertTrue(runCatching { parseAgentAction(payload) }.isFailure)
    }

    @Test fun plannerAndPhoneReplyParsersRespectChatOnlyFlag() {
        val content = JSONObject().put("answer", sampleComposeCode).toString()
        val envelope = JSONObject().put(
            "choices",
            org.json.JSONArray().put(
                JSONObject()
                    .put("finish_reason", "stop")
                    .put("message", JSONObject().put("role", "assistant").put("content", content))
            )
        ).toString().toByteArray()

        val chatResult = parsePlannerReply(envelope, envelope.size, "Explain Compose", emptyList(), agent = true, chatOnly = true)
        assertEquals(AgentAction.Answer(sampleComposeCode), chatResult.action)

        val overlayResult = parsePlannerReply(envelope, envelope.size, "Explain Compose", emptyList(), agent = true, chatOnly = false)
        assertEquals(PlannerError.INVALID_REPLY, overlayResult.error)

        assertEquals(AgentAction.Answer(sampleComposeCode), phoneReply(content, "Explain Compose", emptyList(), agent = true, chatOnly = true).action)
        assertEquals(PlannerError.INVALID_REPLY, phoneReply(content, "Explain Compose", emptyList(), agent = true, chatOnly = false).error)
    }

    @Test fun outputBudgetExpandsOnlyForChatOnlyMode() {
        val chatTurn = AgentTurn("Write a Compose sample", null, emptyList(), emptyList(), standalone = true, chatOnly = true)
        val standaloneTurn = AgentTurn("Hi", null, emptyList(), emptyList(), standalone = true, chatOnly = false)
        assertEquals(CHAT_MAX_TOKENS, outputBudget(chatTurn, phone = false))
        assertEquals(PHONE_CHAT_MAX_TOKENS, outputBudget(chatTurn, phone = true))
        assertEquals(AGENT_MAX_TOKENS, outputBudget(standaloneTurn, phone = false))
    }

    @Test fun chatOnlyPromptReflectsExpandedLimitAndPreservesMcpContext() {
        val mcpCtx = JSONObject().put("skills", org.json.JSONArray().put("compose-basics"))
        val turn = AgentTurn("Show a Compose button", null, emptyList(), emptyList(), standalone = true, chatOnly = true, mcpContext = mcpCtx)
        val msgs = turn.messages(ModelProvider.OPENAI, responses = false)
        val system = msgs.getJSONObject(0).getString("content")
        val userPayload = JSONObject(msgs.getJSONObject(1).getString("content"))
        assertTrue(system.contains(CHAT_ANSWER_LIMIT.toString()))
        assertTrue(system.contains(CHAT_MAX_LINES.toString()))
        assertTrue(system.contains("fenced Markdown code blocks"))
        assertTrue(system.contains("cannot compile APKs"))
        assertEquals(mcpCtx.toString(), userPayload.getJSONObject("mcpContext").toString())
    }

    @Test fun chatHistoryAcceptsLongCodeRepliesAndTruncatesContextSafely() {
        ChatTasks.select(privateChat = false)
        try {
            assertTrue(ChatTasks.chat("Show a Compose screen example", sampleComposeCode))
            assertEquals(sampleComposeCode, ChatTasks.messages.last().reply)
            assertFalse(ChatTasks.chat("Show a leak", "password: superSecretValue"))
            assertEquals(sampleComposeCode, ChatTasks.messages.last().reply)
        } finally {
            ChatTasks.history.firstOrNull { it.title == "Show a Compose screen example" }?.let { ChatTasks.delete(it.id) }
            ChatTasks.select(privateChat = false)
        }
        val longWithEmoji = "a".repeat(CHAT_CONTEXT_REPLY_LIMIT - 2) + "😀tail"
        val truncated = truncateChatContext(longWithEmoji)
        assertTrue(truncated.endsWith("…"))
        assertTrue(truncated.length <= CHAT_CONTEXT_REPLY_LIMIT)
        assertFalse(Character.isHighSurrogate(truncated[truncated.length - 2]))
    }
}
