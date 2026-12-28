package dev.freedive

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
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
class LocalMcpAndTaskPlanTest {

    private class FakeBackend : MobileMcpBackend {
        override fun deviceStatus() = MobileDeviceStatus(
            batteryPercent = 82,
            charging = true,
            online = true,
            screenInteractive = true,
            foregroundPackage = "com.example.demo"
        )

        override fun listInstalledApps(filter: String?): List<MobileAppEntry> {
            val all = listOf(
                MobileAppEntry("YouTube", "com.google.android.youtube"),
                MobileAppEntry("Settings", "com.android.settings"),
                MobileAppEntry("Calculator", "com.android.calculator2")
            )
            return if (filter.isNullOrBlank()) all else all.filter { it.label.contains(filter, true) }
        }

        override fun searchSkills(goal: String, pkg: String?, limit: Int): List<String> =
            listOf("Open search bar before typing query.").take(limit)
    }

    @Test fun taskPlanSplitsEnglishAndBengaliGoalsAndFlagsSensitiveSteps() {
        val en = buildMobileTaskPlan("Open YouTube and search nasheed")
        assertEquals(3, en.steps.size)
        assertEquals(MobileStepKind.OPEN_APP, en.steps[0].kind)
        assertEquals(MobileStepKind.SEARCH, en.steps[1].kind)
        assertEquals(MobileStepKind.VERIFY, en.steps[2].kind)
        assertFalse(en.steps[0].requiresApproval)
        assertFalse(en.steps[1].requiresApproval)

        val bn = buildMobileTaskPlan("বিকাশ খোলো এবং টাকা পাঠাও")
        assertEquals(3, bn.steps.size)
        assertEquals(MobileStepKind.OPEN_APP, bn.steps[0].kind)
        assertEquals(MobileStepKind.CONFIRM_SENSITIVE, bn.steps[1].kind)
        assertTrue(bn.steps[1].requiresApproval)
        assertEquals(MobileStepKind.VERIFY, bn.steps[2].kind)

        val progressed = en.advance(0, StepState.DONE).advance(1, StepState.DONE)
        assertEquals("2/3 done · next: Verify the screen matches the goal", progressed.progressSummary())
        assertFalse(progressed.isComplete)
        assertTrue(progressed.advance(2, StepState.DONE).isComplete)
        assertEquals(progressed, progressed.advance(99, StepState.FAILED))
        assertTrue(buildMobileTaskPlan("   ").steps.isEmpty())
    }

    @Test fun localMcpHandlesProtocolToolsAndRejectsUnsafeRequests() {
        val server = LocalMcpServer(FakeBackend())

        val init = handleJson(server, """{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        assertEquals(MCP_PROTOCOL_VERSION, init.getJSONObject("result").getString("protocolVersion"))
        assertEquals("freedive-mobile-mcp", init.getJSONObject("result").getJSONObject("serverInfo").getString("name"))
        assertNull(server.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        assertEquals("{}", handleJson(server, """{"jsonrpc":"2.0","id":2,"method":"ping"}""").getJSONObject("result").toString())

        val tools = handleJson(server, """{"jsonrpc":"2.0","id":3,"method":"tools/list"}""")
            .getJSONObject("result").getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
        assertEquals(
            setOf(
                "device_status",
                "list_installed_apps",
                "search_skills",
                "plan_mobile_goal",
                "propose_action",
                "memory_save",
                "memory_recall",
                "sequential_think",
                "fetch_url"
            ),
            names
        )

        val status = toolPayload(server, "device_status", JSONObject())
        assertEquals(82, status.getInt("batteryPercent"))
        assertTrue(status.getBoolean("charging"))

        val apps = toolPayload(server, "list_installed_apps", JSONObject().put("filter", "you"))
        assertEquals(1, apps.getJSONArray("apps").length())

        val skills = toolPayload(server, "search_skills", JSONObject().put("goal", "search video"))
        assertEquals(1, skills.getJSONArray("skills").length())

        val plan = toolPayload(server, "plan_mobile_goal", JSONObject().put("goal", "Open YouTube and search music"))
        assertEquals(3, plan.getJSONArray("steps").length())

        val proposal = toolPayload(
            server, "propose_action", JSONObject().put("action", "tap").put("target", "Search")
        )
        assertTrue(proposal.getBoolean("requiresUserApproval"))
        assertFalse(proposal.getBoolean("executed"))

        val blocked = handleJson(
            server,
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"propose_action","arguments":{"action":"shell","target":"rm -rf"}}}"""
        )
        assertEquals(-32602, blocked.getJSONObject("error").getInt("code"))

        val unknown = handleJson(server, """{"jsonrpc":"2.0","id":10,"method":"nope"}""")
        assertEquals(-32601, unknown.getJSONObject("error").getInt("code"))

        val invalidJson = handleJson(server, "{not json")
        assertEquals(-32700, invalidJson.getJSONObject("error").getInt("code"))

        val oversized = handleJson(server, " ".repeat(MAX_MCP_REQUEST_BYTES + 1))
        assertEquals(-32600, oversized.getJSONObject("error").getInt("code"))

        val resources = handleJson(server, """{"jsonrpc":"2.0","id":11,"method":"resources/list"}""")
            .getJSONObject("result").getJSONArray("resources")
        assertEquals(2, resources.length())
        val readOk = handleJson(
            server,
            """{"jsonrpc":"2.0","id":12,"method":"resources/read","params":{"uri":"freedive://skills/guidelines"}}"""
        )
        assertTrue(readOk.getJSONObject("result").getJSONArray("contents").getJSONObject(0).getString("text").isNotBlank())
        val readBad = handleJson(
            server,
            """{"jsonrpc":"2.0","id":13,"method":"resources/read","params":{"uri":"freedive://secret"}}"""
        )
        assertEquals(-32602, readBad.getJSONObject("error").getInt("code"))
    }

    @Test fun pairingTokenIsRedactedAndLoopbackHostEnforcesAuthAndPath() {
        val token = McpPairingToken.generate()
        assertTrue(token.headerValue().length >= 32)
        assertFalse(token.toString().contains(token.headerValue()))
        assertTrue(token.matches(token.headerValue()))
        assertFalse(token.matches("wrong-token"))

        val host = LoopbackMcpHost(LocalMcpServer(FakeBackend()), token)
        host.use {
            it.start()
            assertTrue(it.endpointUrl.startsWith("http://127.0.0.1:"))

            val unauth = post(it.endpointUrl, null, """{"jsonrpc":"2.0","id":1,"method":"ping"}""")
            assertEquals(401, unauth.first)

            val wrongPath = post("http://127.0.0.1:${it.port}/other", token.headerValue(), "{}")
            assertEquals(404, wrongPath.first)

            val ok = post(it.endpointUrl, token.headerValue(), """{"jsonrpc":"2.0","id":1,"method":"ping"}""")
            assertEquals(200, ok.first)
            assertNotNull(JSONObject(ok.second).getJSONObject("result"))
        }
    }

    private fun handleJson(server: LocalMcpServer, raw: String): JSONObject =
        JSONObject(requireNotNull(server.handle(raw)))

    private fun toolPayload(server: LocalMcpServer, name: String, args: JSONObject): JSONObject {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 5)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", name).put("arguments", args))
        val res = handleJson(server, req.toString())
        assertFalse(res.getJSONObject("result").getBoolean("isError"))
        return JSONObject(res.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text"))
    }

    private fun post(url: String, bearer: String?, body: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 3000
            readTimeout = 3000
            setRequestProperty("Content-Type", "application/json")
            if (bearer != null) setRequestProperty("Authorization", "Bearer $bearer")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }
}
