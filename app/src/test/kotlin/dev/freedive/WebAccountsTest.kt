package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAccountsTest {
    @Test fun webAccountsListEveryProviderInOrder() {
        assertEquals(
            listOf("MUSE", "CHATGPT", "CLAUDE", "GEMINI", "DEEPSEEK", "GROK", "PERPLEXITY", "KIMI"),
            WebAccountProvider.entries.map { it.name }
        )
        assertEquals(
            listOf(
                "https://muse.ai",
                "https://chatgpt.com",
                "https://claude.ai",
                "https://gemini.google.com",
                "https://chat.deepseek.com",
                "https://grok.com",
                "https://www.perplexity.ai",
                "https://kimi.ai"
            ),
            WebAccountProvider.entries.map { it.url }
        )
        assertTrue(WebAccountProvider.entries.all { it.url.startsWith("https://") })
    }

    @Test fun eachProviderGetsItsOwnProfileAndButton() {
        val profiles = WebAccountProvider.entries.map { it.profile }
        assertEquals(profiles.size, profiles.toSet().size)
        assertTrue(profiles.all { it.isNotBlank() })
        val buttons = WebAccountProvider.entries.map { it.button }
        assertEquals(buttons.size, buttons.toSet().size)
        val titles = WebAccountProvider.entries.map { it.title }
        assertEquals(titles.size, titles.toSet().size)
    }

    @Test fun geminiNeverOpensInApp() {
        assertFalse(WebAccountProvider.GEMINI.inAppLogin)
        assertEquals(
            WebAccountAction.BLOCKED_IN_APP,
            webAccountAction(WebAccountProvider.GEMINI, multiProfileSupported = true)
        )
        assertEquals(
            WebAccountAction.BLOCKED_IN_APP,
            webAccountAction(WebAccountProvider.GEMINI, multiProfileSupported = false)
        )
        assertTrue(WebAccountProvider.entries.filter { it != WebAccountProvider.GEMINI }.all { it.inAppLogin })
    }

    @Test fun missingMultiProfileDisablesSignInInsteadOfSharing() {
        for (provider in WebAccountProvider.entries.filter { it.inAppLogin }) {
            assertEquals(provider.name, WebAccountAction.OPEN_LOGIN,
                webAccountAction(provider, multiProfileSupported = true))
            assertEquals(provider.name, WebAccountAction.PROFILES_UNSUPPORTED,
                webAccountAction(provider, multiProfileSupported = false))
        }
    }

    @Test fun providerLookupRoundTripsAndRejectsUnknownNames() {
        for (provider in WebAccountProvider.entries) {
            assertEquals(provider, WebAccountProvider.named(provider.name))
        }
        assertNull(WebAccountProvider.named(null))
        assertNull(WebAccountProvider.named(""))
        assertNull(WebAccountProvider.named("OPENROUTER"))
    }
}
