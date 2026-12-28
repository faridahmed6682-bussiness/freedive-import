package dev.freedive

import java.nio.file.Files
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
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
            assertFalse(mem.save("prefs", "sk-1234567890abcdefghij"))
            assertFalse(mem.save("note_a", "ghu_1234567890abcdefghij12345"))
            assertFalse(mem.save("note_b", "AIzaSyAbCdEfGhIjKlMnOpQrStUvWx"))
            assertTrue(mem.save("preferred_lang", "Bengali and English"))
            assertTrue(mem.save("preferred_lang", "Bengali, English"))
            now += 10_000L
            assertTrue(mem.save("timezone", "Asia/Dhaka"))
            assertEquals("timezone", mem.recall("").first().first)
            assertEquals(1, mem.recall("bengali").size)
            assertEquals("Bengali, English", mem.recall("bengali").first().second)

            now += MCP_CACHE_TTL_MS
            assertTrue(mem.recall("bengali").isEmpty())
            assertTrue(mem.recall("dhaka").isEmpty())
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

    @Test
    fun remoteToolCallEnforcesReadOnlyAndParsesResult() {
        assertTrue(isSafeReadOnlyRemoteTool("search_web"))
        assertTrue(isSafeReadOnlyRemoteTool("get_docs"))
        assertTrue(isSafeReadOnlyRemoteTool("list_skills"))
        assertFalse(isSafeReadOnlyRemoteTool("delete_file"))
        assertFalse(isSafeReadOnlyRemoteTool("send_email"))
        assertFalse(isSafeReadOnlyRemoteTool("run_shell"))
        assertFalse(isSafeReadOnlyRemoteTool("create_issue"))
        assertFalse(isSafeReadOnlyRemoteTool("update_page"))
        assertFalse(isSafeReadOnlyRemoteTool("tap"))

        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = """{"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"Result from MCP"}],"isError":false}}"""
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val client = RemoteMcpClient(http)

        val blocked = client.callTool("https://mcp.example.com/mcp", "tok", "delete_file", JSONObject())
        assertFalse(blocked.ok)
        assertEquals("tool_not_read_only", blocked.error)

        val ok = client.callTool("https://mcp.example.com/mcp", "tok", "search_docs", JSONObject().put("query", "compose"))
        assertTrue(ok.ok)
        assertEquals("Result from MCP", ok.text)
    }

    @Test
    fun chatContextRunnerExecutesMemorySkillsDeviceAndReadOnlyRemote() {
        val dir = Files.createTempDirectory("freedive-mcp-runner-test").toFile()
        try {
            val cache = McpOnDemandCache(dir)
            val mem = McpMemoryStore(cache)
            assertEquals("https://example.com/docs", extractFirstHttpsUrl("Check https://example.com/docs."))
            assertNull(extractFirstHttpsUrl("Check http://example.com/docs"))
            assertNotNull(extractMemorySave("Remember my favorite tea is green tea"))
            assertNotNull(extractMemorySave("মনে রাখো কাল মিটিং ১০টায়"))

            val backend = object : MobileMcpBackend {
                override fun deviceStatus() = MobileDeviceStatus(88, true, true, true, null)
                override fun listInstalledApps(filter: String?) = emptyList<MobileAppEntry>()
                override fun searchSkills(goal: String, pkg: String?, limit: Int) = listOf("Use Compose LazyColumn")
            }
            val fakeHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val body = """{"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"Official Compose docs snippet"}],"isError":false}}"""
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            // Android Skills is offline-only (bundled rules, no hosted
            // endpoint), so it must never be called remotely from chat.
            // The read-only remote leg is exercised via Context7 instead.
            cache.put("manifest", McpConnectorPreset.CONTEXT7.name, "resolve-library-id\nquery-docs")
            McpSessionStore.putConnector(
                McpConnectorState(
                    preset = McpConnectorPreset.ANDROID_SKILLS,
                    url = "",
                    token = "",
                    connected = true,
                    toolCount = 2
                )
            )
            McpSessionStore.putConnector(
                McpConnectorState(
                    preset = McpConnectorPreset.CONTEXT7,
                    url = "https://mcp.context7.com/mcp",
                    token = "",
                    connected = true,
                    toolCount = 2
                )
            )
            try {
                val ctx = McpChatContextRunner.collectForChat(
                    goal = "Remember my Compose guide preference",
                    backend = backend,
                    skillLookup = { listOf("Prefer remember for state") },
                    memory = mem,
                    cache = cache
                )
                assertNotNull(ctx)
                assertTrue(ctx!!.getBoolean("memorySaved"))
                assertEquals(1, ctx.getJSONArray("memoryNotes").length())

                val skillCtx = McpChatContextRunner.collectForChat(
                    goal = "How to use Compose skill",
                    backend = backend,
                    skillLookup = { listOf("Prefer remember for state") },
                    remoteClient = RemoteMcpClient(fakeHttp),
                    cache = cache,
                    memory = mem,
                    connectedPresets = setOf(
                        McpConnectorPreset.ANDROID_SKILLS,
                        McpConnectorPreset.CONTEXT7
                    )
                )
                assertNotNull(skillCtx)
                assertEquals(1, skillCtx!!.getJSONArray("skills").length())
                assertEquals(1, skillCtx.getJSONArray("remoteResults").length())
                assertEquals("resolve-library-id", skillCtx.getJSONArray("remoteResults").getJSONObject(0).getString("tool"))

                val turn = AgentTurn("How to use Compose skill", null, emptyList(), emptyList(), standalone = true, chatOnly = true, mcpContext = skillCtx)
                val messages = turn.messages(ModelProvider.OPENAI)
                assertTrue(messages.toString().contains("mcpContext"))
            } finally {
                McpSessionStore.removeConnector(McpConnectorPreset.ANDROID_SKILLS)
                McpSessionStore.removeConnector(McpConnectorPreset.CONTEXT7)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
