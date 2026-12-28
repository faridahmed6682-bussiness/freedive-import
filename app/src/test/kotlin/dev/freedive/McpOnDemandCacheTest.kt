package dev.freedive

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class McpOnDemandCacheTest {

    @Test
    fun cacheExpiresEntriesAfterTwentyFourHours() {
        val dir = Files.createTempDirectory("freedive-mcp-cache-test").toFile()
        try {
            var now = 1_000_000L
            val cache = McpOnDemandCache(dir, ttlMs = MCP_CACHE_TTL_MS, clockMs = { now })

            assertTrue(cache.put("fetch", "https://example.com", "Hello world"))
            assertEquals("Hello world", cache.get("fetch", "https://example.com"))
            assertEquals(1, cache.stats().entries)

            // Still valid just before 24h.
            now += MCP_CACHE_TTL_MS - 1_000L
            assertEquals("Hello world", cache.get("fetch", "https://example.com"))

            // Expired at 24h and auto-deleted.
            now += 1_000L
            assertNull(cache.get("fetch", "https://example.com"))
            val stats = cache.stats()
            assertEquals(0, stats.entries)
            assertEquals(0L, stats.totalBytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cacheEnforcesEntryBoundsAndRejectsOversizedPayloads() {
        val dir = Files.createTempDirectory("freedive-mcp-bounds-test").toFile()
        try {
            val cache = McpOnDemandCache(dir, maxEntries = 3, maxEntryBytes = 64)
            assertFalse(cache.put("manifest", "huge", "x".repeat(100)))
            assertTrue(cache.put("manifest", "../escape", "one"))
            Thread.sleep(10)
            assertTrue(cache.put("manifest", "two", "two"))
            Thread.sleep(10)
            assertTrue(cache.put("manifest", "three", "three"))
            Thread.sleep(10)
            assertTrue(cache.put("manifest", "four", "four"))
            assertEquals(3, cache.stats().entries)
            assertNotNull(cache.get("manifest", "four"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun memoryStoreRejectsSecretsAndPersistsInExpiringCache() {
        val dir = Files.createTempDirectory("freedive-mcp-mem-test").toFile()
        try {
            var now = 5_000_000L
            val cache = McpOnDemandCache(dir, clockMs = { now })
            val mem = McpMemoryStore(cache)

            assertFalse(mem.save("bank_pin", "123456"))
            assertFalse(mem.save("my_token", "password is secret"))
            assertTrue(mem.save("preferred_lang", "Bengali and English"))
            assertEquals(1, mem.recall("bengali").size)

            now += MCP_CACHE_TTL_MS
            assertTrue(mem.recall("bengali").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sequentialThinkingCapsSteps() {
        val trace = SequentialThinkingTrace()
        var last = trace.record("Step 1", nextNeeded = true, stepNumber = 1)
        assertEquals(1, last.optInt("step"))
        assertTrue(last.optBoolean("nextThoughtNeeded"))

        last = trace.record("Final step", nextNeeded = true, stepNumber = 12)
        assertEquals(12, last.optInt("step"))
        assertFalse(last.optBoolean("nextThoughtNeeded"))
    }

    @Test
    fun fetchUrlBlocksSsrfAndStripsScripts() {
        assertTrue(isSafePublicFetchUrl("https://example.com/docs"))
        assertFalse(isSafePublicFetchUrl("http://example.com/docs"))
        assertFalse(isSafePublicFetchUrl("https://127.0.0.1/admin"))
        assertFalse(isSafePublicFetchUrl("https://localhost/secret"))
        assertFalse(isSafePublicFetchUrl("https://192.168.1.1/"))
        assertFalse(isSafePublicFetchUrl("https://10.0.0.1/"))
        assertFalse(isSafePublicFetchUrl("https://169.254.169.254/latest/meta-data/"))
        assertFalse(isSafePublicFetchUrl("https://user:pass@example.com/"))
        assertFalse(isSafePublicFetchUrl("file:///etc/passwd"))

        val clean = htmlToCleanText("<html><head><title>T</title></head><body><script>alert(1)</script><h1>Hello</h1><p>A &amp; B</p></body></html>")
        assertFalse(clean.contains("alert"))
        assertTrue(clean.contains("Hello"))
        assertTrue(clean.contains("A & B"))
    }

    @Test
    fun chatRouterLoadsOnlyRelevantToolsAndPresets() {
        val connected = setOf(
            McpConnectorPreset.OBSCURA,
            McpConnectorPreset.ANDROID_SKILLS,
            McpConnectorPreset.GITHUB,
            McpConnectorPreset.NOTION
        )
        val (memTools, memPresets) = selectOnDemandMcpTools("Remember my meeting time", connected)
        assertTrue(OnDemandMcpTool.MEMORY in memTools)
        assertTrue(memPresets.isEmpty())

        val (webTools, webPresets) = selectOnDemandMcpTools("Summarize https://example.com/article", connected)
        assertTrue(OnDemandMcpTool.FETCH_URL in webTools)
        assertTrue(McpConnectorPreset.OBSCURA in webPresets)
        assertFalse(McpConnectorPreset.NOTION in webPresets)

        val (skillTools, skillPresets) = selectOnDemandMcpTools("How to configure Compose Gradle skill", connected)
        assertTrue(OnDemandMcpTool.SKILLS in skillTools)
        assertTrue(McpConnectorPreset.ANDROID_SKILLS in skillPresets)
    }
}
