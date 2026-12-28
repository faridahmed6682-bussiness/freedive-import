package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOAuthTest {

    @Test fun pkceChallengeMatchesRfc7636Vector() {
        // RFC 7636 appendix B test vector.
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            pkceChallenge(verifier)
        )
    }

    @Test fun authorizeUrlCarriesPkceStateAndResource() {
        val url = notionAuthorizeUrl("client-123", "state-abc", "challenge-xyz")
        assertTrue(url.startsWith("https://mcp.notion.com/authorize?"))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("client_id=client-123"))
        assertTrue(url.contains("redirect_uri=dev.freedive.control%3A%2Foauth%2Fnotion"))
        assertTrue(url.contains("state=state-abc"))
        assertTrue(url.contains("code_challenge=challenge-xyz"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("resource=https%3A%2F%2Fmcp.notion.com%2Fmcp"))
    }

    @Test fun tokenResponseParsing() {
        val tokens = parseOAuthTokens(
            """{"access_token":"at-1","refresh_token":"rt-1","token_type":"bearer","expires_in":28800}""",
            nowMs = 1_000_000L
        )
        assertNotNull(tokens)
        assertEquals("at-1", tokens!!.accessToken)
        assertEquals("rt-1", tokens.refreshToken)
        assertEquals(1_000_000L + 28_800_000L, tokens.expiresAtMs)
        assertFalse(tokens.toString().contains("at-1"))
        assertNull(parseOAuthTokens("""{"error":"invalid_grant"}"""))
        assertNull(parseOAuthTokens("not json"))
    }

    @Test fun pendingOAuthExpires() {
        val pending = PendingMcpOAuth(
            preset = McpConnectorPreset.NOTION,
            clientId = "c",
            codeVerifier = "v",
            state = "s",
            createdAtMs = 0L
        )
        assertFalse(pending.isExpired(60_000L))
        assertTrue(pending.isExpired(11 * 60_000L))
        assertFalse(pending.toString().contains("codeVerifier"))
    }

    @Test fun googleScopesAreReadOnly() {
        assertTrue(GOOGLE_OAUTH_SCOPES.all { it.endsWith(".readonly") })
        assertTrue(GOOGLE_OAUTH_SCOPES.any { it.contains("gmail") })
        assertFalse(GOOGLE_OAUTH_SCOPES.any { it.contains("send") || it.contains("modify") })
    }

    @Test fun googleChatToolIsReadOnlySearch() {
        assertEquals(
            "search_threads",
            selectRemoteTool(
                McpConnectorPreset.GOOGLE_WORKSPACE,
                listOf("send_message", "search_threads")
            )
        )
        assertNull(
            selectRemoteTool(McpConnectorPreset.GOOGLE_WORKSPACE, listOf("send_message"))
        )
    }

    @Test fun notionChatToolIsReadOnlySearch() {
        assertEquals(
            "notion-search",
            selectRemoteTool(McpConnectorPreset.NOTION, listOf("notion-create-pages", "notion-search"))
        )
        assertNull(selectRemoteTool(McpConnectorPreset.NOTION, listOf("notion-create-pages")))
    }
}
