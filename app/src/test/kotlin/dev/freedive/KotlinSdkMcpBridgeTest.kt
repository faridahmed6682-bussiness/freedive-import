package dev.freedive

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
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
class KotlinSdkMcpBridgeTest {

    private class StubBackend : MobileMcpBackend {
        override fun deviceStatus() = MobileDeviceStatus(
            batteryPercent = 91,
            charging = false,
            online = true,
            screenInteractive = true,
            foregroundPackage = "com.example.player"
        )

        override fun listInstalledApps(filter: String?) = listOf(
            MobileAppEntry("Music", "com.example.player"),
            MobileAppEntry("Notes", "com.example.notes")
        ).filter { filter.isNullOrBlank() || it.label.contains(filter, true) }

        override fun searchSkills(goal: String, pkg: String?, limit: Int) =
            listOf("Tap Play after selecting a track.").take(limit)
    }

    private class StubDriver(private val queue: McpApprovalQueue) : AccessibilityBridgeDriver {
        var connected = true
        val executions = AtomicInteger(0)

        override fun isConnected() = connected

        override fun readUiTree(): McpUiReadResult {
            if (!connected) return McpUiReadResult.Unavailable("accessibility_disconnected")
            return McpUiReadResult.Ok(
                McpUiSnapshot(
                    packageName = "com.example.player",
                    windowId = 42,
                    needsUser = false,
                    nodes = listOf(
                        McpUiNode(
                            index = 1,
                            label = "Play",
                            clickable = true,
                            longClickable = false,
                            editable = false,
                            scrollable = false,
                            checked = null,
                            selected = false,
                            bounds = listOf(10, 20, 110, 80)
                        )
                    )
                )
            )
        }

        override fun prepareAction(kind: McpActionKind, target: String, text: String?): McpPrepareResult {
            if (buildControlStep(kind, target, text) == null && kind != McpActionKind.OPEN_APP) {
                return McpPrepareResult.Rejected("invalid_action_arguments")
            }
            val req = queue.enqueue(
                kind = kind,
                target = target,
                text = text,
                expectedPackage = "com.example.player",
                expectedWindowId = 42
            ) ?: return McpPrepareResult.Rejected("approval_queue_full")
            return McpPrepareResult.Ready(req)
        }

        override fun executeApproved(request: McpApprovalRequest): McpExecutionResult {
            executions.incrementAndGet()
            return McpExecutionResult(
                state = McpApprovalState.EXECUTED,
                note = "Tapped ${request.target}",
                screenChanged = true,
                foregroundAfter = "com.example.player"
            )
        }
    }

    @Test fun approvalQueueIsSingleUseRedactedAndCapsPending() {
        val queue = McpApprovalQueue()
        val driver = StubDriver(queue)
        val created = mutableListOf<McpApprovalRequest>()
        repeat(MAX_MCP_PENDING_APPROVALS) { idx ->
            val req = queue.enqueue(McpActionKind.TYPE, "Search", text = "secret_note_$idx")
            assertNotNull(req)
            created.add(req!!)
        }
        assertNull(queue.enqueue(McpActionKind.TAP, "Play"))
        assertEquals(MAX_MCP_PENDING_APPROVALS, queue.pendingCount())
        assertFalse(created[0].toString().contains("secret_note_0"))

        val approved = queue.approveOnce(created[0].id) { driver.executeApproved(it) }
        assertNotNull(approved)
        assertEquals(McpApprovalState.EXECUTED, approved?.state)
        assertEquals(1, driver.executions.get())
        // Single-use: approving the same ID again is ignored cleanly.
        assertNull(queue.approveOnce(created[0].id) { driver.executeApproved(it) })
        assertEquals(1, driver.executions.get())

        assertTrue(queue.deny(created[1].id))
        assertEquals(McpApprovalState.DENIED, queue.find(created[1].id)?.state)

        val cancelled = queue.cancelAll("Emergency stop")
        assertEquals(MAX_MCP_PENDING_APPROVALS - 2, cancelled)
        assertEquals(0, queue.pendingCount())
    }

    @Test fun buildControlStepRejectsPrivateValuesAndInvalidScrolls() {
        assertNull(buildControlStep(McpActionKind.TYPE, "Search", "my password 1234"))
        assertNull(buildControlStep(McpActionKind.SCROLL, "diagonal", null))
        assertEquals(ControlStep.Back, buildControlStep(McpActionKind.BACK, "back", null))
        assertEquals(
            ControlStep.Scroll(ScrollDirection.DOWN),
            buildControlStep(McpActionKind.SCROLL, "down", null)
        )
        val screen = ControlScreen(
            packageName = "com.example.demo",
            windowId = 7,
            targets = listOf(
                ControlTarget(
                    label = "Play",
                    node = ControlNode("0.1", 1, "android.widget.Button", "play_btn", null),
                    left = 0, top = 0, right = 100, bottom = 50,
                    clickable = true
                )
            )
        )
        val snap = screen.toMcpUiSnapshot()
        assertEquals("com.example.demo", snap.packageName)
        assertEquals(1, snap.nodes.size)
        assertEquals("Play", snap.nodes[0].label)
        assertTrue(snap.toJsonObject().getString("untrustedDataNotice").contains("untrusted data"))
    }

    @Test fun kotlinSdkHostServesSseAndPostWithTokenAuthAndApprovalFlow() {
        val token = McpPairingToken.generate()
        val queue = McpApprovalQueue()
        val driver = StubDriver(queue)
        val host = KotlinSdkMcpHost(StubBackend(), driver, queue, token)

        host.use {
            it.start()
            assertTrue(it.endpointUrl.startsWith("http://127.0.0.1:"))

            // Unauthenticated POST & GET must both fail with 401.
            assertEquals(401, post(it.endpointUrl, null, """{"jsonrpc":"2.0","id":1,"method":"ping"}""").first)
            val sseUnauth = (URL(it.endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3000
                readTimeout = 3000
            }
            assertEquals(401, sseUnauth.responseCode)
            sseUnauth.disconnect()

            // Authenticated HTTP JSON-RPC 2.0 flow with read_ui_tree + approval queue.
            val toolsRes = post(it.endpointUrl, token.headerValue(), """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
            assertEquals(200, toolsRes.first)
            val toolNames = JSONObject(toolsRes.second).getJSONObject("result").getJSONArray("tools")
                .let { arr -> (0 until arr.length()).map { i -> arr.getJSONObject(i).getString("name") }.toSet() }
            assertTrue(toolNames.containsAll(setOf("read_ui_tree", "propose_action", "get_action_status", "device_status")))

            val treeRes = post(
                it.endpointUrl,
                token.headerValue(),
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"read_ui_tree","arguments":{}}}"""
            )
            assertEquals(200, treeRes.first)
            val treePayload = JSONObject(
                JSONObject(treeRes.second).getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
            )
            assertEquals("com.example.player", treePayload.getString("packageName"))
            assertEquals(1, treePayload.getInt("nodeCount"))

            val proposeRes = post(
                it.endpointUrl,
                token.headerValue(),
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"propose_action","arguments":{"action":"tap","target":"Play"}}}"""
            )
            assertEquals(200, proposeRes.first)
            val proposed = JSONObject(
                JSONObject(proposeRes.second).getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
            )
            val reqId = proposed.getString("requestId")
            assertEquals("pending_user_approval", proposed.getString("status"))
            assertTrue(proposed.getBoolean("requiresUserApproval"))
            assertFalse(proposed.getBoolean("executed"))
            assertEquals(1, queue.pendingCount())

            // Approve once as the user, then confirm via get_action_status.
            queue.approveOnce(reqId) { approved -> driver.executeApproved(approved) }
            val statusRes = post(
                it.endpointUrl,
                token.headerValue(),
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"get_action_status","arguments":{"requestId":"$reqId"}}}"""
            )
            val statusPayload = JSONObject(
                JSONObject(statusRes.second).getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
            )
            assertEquals("executed", statusPayload.getString("status"))
            assertTrue(statusPayload.getBoolean("executed"))
            assertTrue(statusPayload.getBoolean("screenChanged"))

            // Official modelcontextprotocol/kotlin-sdk SSE transport handshake test.
            val sseConn = (URL(it.endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Authorization", "Bearer ${token.headerValue()}")
            }
            assertEquals(200, sseConn.responseCode)
            BufferedReader(InputStreamReader(sseConn.inputStream, Charsets.UTF_8)).use { reader ->
                var endpointPath: String? = null
                for (i in 0 until 10) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data:") && line.contains("/mcp/message")) {
                        endpointPath = line.removePrefix("data:").trim()
                        break
                    }
                }
                assertNotNull("Expected SSE endpoint event from kotlin-sdk", endpointPath)

                val postUrl = "http://127.0.0.1:${it.port}$endpointPath"
                val initPost = post(
                    postUrl,
                    token.headerValue(),
                    """{"jsonrpc":"2.0","id":10,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}"""
                )
                assertTrue("Expected 202 from SSE POST, got ${initPost.first}", initPost.first in 200..299)

                val sdkLines = mutableListOf<String>()
                var sdkInitReply: String? = null
                for (i in 0 until 15) {
                    val line = reader.readLine() ?: break
                    sdkLines.add(line)
                    if (line.startsWith("data:") && line.contains("\"jsonrpc\"")) {
                        sdkInitReply = line.removePrefix("data:").trim()
                        break
                    }
                }
                assertNotNull("Expected initialize response over kotlin-sdk SSE, got $sdkLines", sdkInitReply)
                val initJson = JSONObject(sdkInitReply!!)
                assertTrue("Unexpected error in SSE initialize reply: $initJson", initJson.has("result"))
                assertEquals(
                    "freedive-accessibility-mcp",
                    initJson.getJSONObject("result").getJSONObject("serverInfo").getString("name")
                )
            }
            sseConn.disconnect()

            // Enqueue another item and confirm host.close() cancels it automatically.
            queue.enqueue(McpActionKind.BACK, "back")
            assertEquals(1, queue.pendingCount())
        }
        assertEquals(0, queue.pendingCount())
    }

    private fun post(url: String, bearer: String?, body: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 5000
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
