package dev.freedive

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class McpHubAndGitHubTest {

    @Test fun validatorsAcceptSafeValuesAndRejectUnsafeOnes() {
        assertTrue(isValidMcpEndpoint("https://mcp.notion.com/mcp", "ntn_secret"))
        assertTrue(isValidMcpEndpoint("http://127.0.0.1:8765/mcp", ""))
        assertFalse(isValidMcpEndpoint("http://127.0.0.1:8765/mcp", "tok"))
        assertFalse(isValidMcpEndpoint("http://example.com/mcp", ""))
        assertFalse(isValidMcpEndpoint("https://user:pass@example.com/mcp", ""))
        assertFalse(isValidMcpEndpoint("https://example.com/mcp#frag", ""))

        assertTrue(isValidGitHubRepo("octocat/hello-world"))
        assertFalse(isValidGitHubRepo("octocat/../evil"))
        assertFalse(isValidGitHubRepo("onlyowner"))
        assertFalse(isValidGitHubRepo("a/b/c"))

        assertTrue(isValidGitHubBranch("main"))
        assertTrue(isValidGitHubBranch("feature/mcp-hub"))
        assertFalse(isValidGitHubBranch("../main"))
        assertFalse(isValidGitHubBranch("/main"))

        assertTrue(isValidWorkflowFile("android.yml"))
        assertTrue(isValidWorkflowFile("ci_build.yaml"))
        assertFalse(isValidWorkflowFile("../android.yml"))
        assertFalse(isValidWorkflowFile("run.sh"))
    }

    @Test fun remoteMcpClientProbesJsonAndSseResponses() {
        val seenMethods = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("Bearer tok-123", req.header("Authorization"))
            assertEquals(MCP_PROTOCOL_VERSION, req.header("MCP-Protocol-Version"))
            val requestBody = okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()
            val method = org.json.JSONObject(requestBody).optString("method")
            seenMethods.add(method)
            if (method != "initialize") assertEquals("sess-1", req.header("Mcp-Session-Id"))
            val (code, body) = when (method) {
                "initialize" -> 200 to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$MCP_PROTOCOL_VERSION"}}"""
                "notifications/initialized" -> 202 to ""
                else -> 200 to "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\nevent: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"search\"},{\"name\":\"fetch\"}]}}\n\n"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .header("Mcp-Session-Id", "sess-1")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val result = RemoteMcpClient(http).probe("https://mcp.example.com/mcp", "tok-123")
        assertTrue(result.ok)
        assertEquals(listOf("search", "fetch"), result.toolNames)
        assertEquals(listOf("initialize", "notifications/initialized", "tools/list"), seenMethods)

        val invalid = RemoteMcpClient(http).probe("http://insecure.example.com/mcp", "")
        assertFalse(invalid.ok)
        assertEquals("invalid_url", invalid.error)
    }

    @Test fun probeNeverReportsConnectedWithoutTools() {
        fun httpFor(listCode: Int, listBody: String) = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val requestBody = okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()
            val method = org.json.JSONObject(requestBody).optString("method")
            val (code, body) = when (method) {
                "initialize" -> 200 to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$MCP_PROTOCOL_VERSION"}}"""
                "notifications/initialized" -> 202 to ""
                else -> listCode to listBody
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

        val empty = RemoteMcpClient(httpFor(200, """{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}"""))
            .probe("https://mcp.example.com/mcp", "")
        assertFalse(empty.ok)
        assertEquals("no_tools", empty.error)

        val failed = RemoteMcpClient(httpFor(500, "{}")).probe("https://mcp.example.com/mcp", "")
        assertFalse(failed.ok)

        val unauthorized = RemoteMcpClient(httpFor(401, "")).probe("https://mcp.tavily.com/mcp", "")
        assertFalse(unauthorized.ok)
    }

    @Test fun presetsArePreconfiguredHonestly() {
        assertEquals("https://mcp.context7.com/mcp", McpConnectorPreset.CONTEXT7.defaultUrl)
        assertEquals("https://mcp.exa.ai/mcp", McpConnectorPreset.EXA.defaultUrl)
        // Tavily key is a server secret behind the proxy — no key
        // field, no direct mcp.tavily.com URL in the app.
        assertEquals(TAVILY_PROXY_URL, McpConnectorPreset.TAVILY.defaultUrl)
        assertTrue(isTavilyProxyUrl(McpConnectorPreset.TAVILY.defaultUrl))
        assertFalse(isTavilyProxyUrl("https://mcp.tavily.com/mcp"))
        assertEquals(McpPresetAvailability.READY_NO_KEY, McpConnectorPreset.CONTEXT7.availability)
        assertEquals(McpPresetAvailability.READY_NO_KEY, McpConnectorPreset.EXA.availability)
        // No key field anywhere: Tavily runs through the key-holding proxy
        // (Cloudflare Worker once deployed), Notion signs in via OAuth,
        // skills/fetch run offline, Google signs in via Play Services.
        assertEquals(McpPresetAvailability.READY_NO_KEY, McpConnectorPreset.TAVILY.availability)
        // Connect goes to the Cloudflare Worker proxy (key = Worker
        // secret), not Render and never direct with an app-side key.
        assertEquals(
            "https://freedive-mcp-proxy.faridahmed6682.workers.dev/tavily",
            presetConnectUrl(McpConnectorPreset.TAVILY)
        )
        assertTrue(isTavilyProxyUrl(presetConnectUrl(McpConnectorPreset.TAVILY)))
        assertEquals(McpPresetAvailability.OAUTH_READY, McpConnectorPreset.NOTION.availability)
        assertEquals(McpPresetAvailability.OFFLINE_READY, McpConnectorPreset.ANDROID_SKILLS.availability)
        assertEquals(McpPresetAvailability.OFFLINE_READY, McpConnectorPreset.OBSCURA.availability)
        assertEquals(McpPresetAvailability.OAUTH_READY, McpConnectorPreset.GOOGLE_WORKSPACE.availability)
        assertTrue(googleWorkspaceMcpEndpoints.all { it.startsWith("https://") && it.endsWith("/mcp/v1self") })
        assertFalse(isValidMcpEndpoint("https://mcp.tavily.com/mcp?tavilyApiKey=secret", ""))
    }

    @Test fun tavilyProxySendsPairingNeverAKey() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            // Pairing header only: even a stale stored token must not
            // ride to the proxy as Authorization / x-api-key.
            assertEquals("pairing-abc", req.header("x-nexus-pairing"))
            assertNull(req.header("Authorization"))
            assertNull(req.header("x-api-key"))
            val method = org.json.JSONObject(
                okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()
            ).optString("method")
            val (code, body) = when (method) {
                "initialize" -> 200 to """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$MCP_PROTOCOL_VERSION"}}"""
                "notifications/initialized" -> 202 to ""
                else -> 200 to """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"tavily-search"}]}}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = RemoteMcpClient(
            client = http,
            pairingHeader = { "pairing-abc" },
            proxyClient = http
        )
        val result = client.probe(TAVILY_PROXY_URL, "stale-token-must-not-send")
        assertTrue(result.ok)
        assertEquals(listOf("tavily-search"), result.toolNames)
    }

    @Test fun gitHubSyncClientVerifiesFetchesStatusAndDispatchesWorkflow() {
        val seen = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seen.add("${req.method} ${req.url.encodedPath}")
            val (code, body) = when {
                req.url.encodedPath == "/user" -> 200 to """{"login":"octocat"}"""
                req.url.encodedPath == "/repos/octocat/freedive/branches/main" ->
                    200 to """{"commit":{"sha":"abcdef123456","commit":{"message":"Add MCP hub\nDetails"}}}"""
                req.url.encodedPath == "/repos/octocat/freedive/actions/runs" ->
                    200 to """{"workflow_runs":[{"status":"completed","conclusion":"success"}]}"""
                req.url.encodedPath == "/repos/octocat/freedive/releases/latest" ->
                    200 to """{"tag_name":"v1.2.0","html_url":"https://github.com/octocat/freedive/releases/tag/v1.2.0"}"""
                req.method == "POST" && req.url.encodedPath == "/repos/octocat/freedive/actions/workflows/android.yml/dispatches" ->
                    204 to ""
                else -> 404 to "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val client = GitHubSyncClient(http)
        assertEquals("octocat", client.verifyAccount("ghp_synthetic_token"))

        val snap = client.fetchStatus("ghp_synthetic_token", "octocat/freedive", "main")
        assertNotNull(snap)
        assertEquals("abcdef1 · Add MCP hub", snap?.commitSummary)
        assertEquals("success", snap?.ciSummary)
        assertEquals("v1.2.0", snap?.latestReleaseTag)
        assertTrue(snap?.latestReleaseUrl?.startsWith("https://github.com/") == true)

        assertTrue(client.dispatchWorkflow("ghp_synthetic_token", "octocat/freedive", "android.yml", "main"))
        assertFalse(client.dispatchWorkflow("ghp_synthetic_token", "bad/repo/name", "android.yml", "main"))
        assertNull(client.fetchStatus("ghp_synthetic_token", "../evil", "main"))
    }

    @Test fun sessionStoreRedactsTokensAndTracksState() {
        val gh = GitHubSessionState(username = "octocat", token = "ghp_super_secret", ownerRepo = "octocat/app")
        assertTrue(gh.connected)
        assertFalse(gh.toString().contains("ghp_super_secret"))

        val state = McpConnectorState(
            preset = McpConnectorPreset.NOTION,
            url = "https://mcp.notion.com/mcp",
            token = "ntn_super_secret",
            connected = true,
            toolCount = 5
        )
        assertFalse(state.toString().contains("ntn_super_secret"))

        val oldToken = McpSessionStore.localToken
        val rotated = McpSessionStore.rotateLocalToken()
        assertFalse(oldToken.matches(rotated.headerValue()))
    }

    @Test fun mcpHubStringsMatchBetweenDefaultAndZhCn() {
        fun stringKeys(path: String): Set<String> {
            val file = listOf(File(path), File("../$path")).firstOrNull { it.exists() }
            assertNotNull("Missing $path", file)
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            return (0 until nodes.length)
                .map { nodes.item(it).attributes.getNamedItem("name").nodeValue }
                .toSet()
        }
        assertEquals(
            stringKeys("src/main/res/values/mcp_hub.xml"),
            stringKeys("src/main/res/values-zh-rCN/mcp_hub.xml")
        )
    }
}
