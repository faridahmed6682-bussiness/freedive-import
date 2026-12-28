package dev.freedive

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal const val MCP_PROTOCOL_VERSION = "2025-03-26"
internal const val MAX_MCP_REQUEST_BYTES = 64 * 1024
private const val MAX_MCP_HEADER_BYTES = 8 * 1024
private const val MAX_MCP_APPS_RETURNED = 60
private const val MAX_MCP_SKILLS_RETURNED = 5
private const val MCP_SOCKET_TIMEOUT_MS = 5_000

private val allowedProposedActions = setOf("open", "tap", "type", "scroll")

// Ephemeral pairing credential for optional loopback-only MCP access (never persisted or logged).
internal class McpPairingToken(private val value: String) {
    init {
        require(value.length >= 32) { "MCP pairing token must be at least 32 characters" }
    }

    fun headerValue(): String = value

    fun matches(candidate: String?): Boolean {
        if (candidate == null) return false
        return MessageDigest.isEqual(
            value.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8)
        )
    }

    override fun toString(): String = "McpPairingToken(redacted)"

    companion object {
        fun generate(): McpPairingToken {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return McpPairingToken(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
        }
    }
}

internal data class MobileDeviceStatus(
    val batteryPercent: Int,
    val charging: Boolean,
    val online: Boolean,
    val screenInteractive: Boolean,
    val foregroundPackage: String?
)

internal data class MobileAppEntry(val label: String, val packageName: String)

internal interface MobileMcpBackend {
    fun deviceStatus(): MobileDeviceStatus
    fun listInstalledApps(filter: String?): List<MobileAppEntry>
    fun searchSkills(goal: String, pkg: String?, limit: Int): List<String>
}

// Read-only Android backend using standard non-dangerous system APIs.
internal class AndroidMobileMcpBackend(private val context: Context) : MobileMcpBackend {
    private val appContext = context.applicationContext

    override fun deviceStatus(): MobileDeviceStatus {
        val batteryIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        val pm = appContext.getSystemService(PowerManager::class.java)
        val interactive = pm?.isInteractive == true
        val foreground = ControlService.connected?.rootInActiveWindow?.packageName?.toString()
        return MobileDeviceStatus(percent, charging, online, interactive, foreground)
    }

    override fun listInstalledApps(filter: String?): List<MobileAppEntry> {
        return try {
            val pm = appContext.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val query = filter?.trim()?.take(80).orEmpty()
            pm.queryIntentActivities(intent, 0)
                .map { MobileAppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
                .filter { query.isEmpty() || it.label.contains(query, true) || it.packageName.contains(query, true) }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
                .take(MAX_MCP_APPS_RETURNED)
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun searchSkills(goal: String, pkg: String?, limit: Int): List<String> =
        BundledSkills.search(appContext, goal, pkg, limit.coerceIn(1, MAX_MCP_SKILLS_RETURNED))
}

// Pure Kotlin JSON-RPC 2.0 MCP server for PC-free, on-device mobile tools and bundled skills.
// Never exposes shell execution, secrets, or unapproved UI actions.
internal class LocalMcpServer(
    private val backend: MobileMcpBackend,
    private val driver: AccessibilityBridgeDriver? = null,
    private val approvalQueue: McpApprovalQueue? = null,
    private val memory: McpMemoryStore = McpMemoryStore(),
    private val thinking: SequentialThinkingTrace = SequentialThinkingTrace(),
    private val fetcher: SafeWebFetchClient = SafeWebFetchClient()
) {

    fun handle(rawJson: String): String? {
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_MCP_REQUEST_BYTES) {
            return errorResponse(JSONObject.NULL, -32600, "Request exceeds size limit").toString()
        }
        val req = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return errorResponse(JSONObject.NULL, -32700, "Invalid JSON").toString()
        }
        val id = if (req.has("id")) req.get("id") else JSONObject.NULL
        if (req.optString("jsonrpc") != "2.0") {
            return errorResponse(id, -32600, "Expected jsonrpc 2.0").toString()
        }
        val method = req.optString("method")
        if (method.isEmpty()) {
            return errorResponse(id, -32600, "Missing method").toString()
        }
        if (method == "notifications/initialized") return null
        val params = req.optJSONObject("params") ?: JSONObject()
        val reply = when (method) {
            "initialize" -> okResponse(id, initializeResult())
            "ping" -> okResponse(id, JSONObject())
            "tools/list" -> okResponse(id, JSONObject().put("tools", toolDefinitions()))
            "tools/call" -> handleToolCall(id, params)
            "resources/list" -> okResponse(id, JSONObject().put("resources", resourceDefinitions()))
            "resources/read" -> handleResourceRead(id, params)
            else -> errorResponse(id, -32601, "Method not found")
        }
        return reply.toString()
    }

    private fun initializeResult(): JSONObject = JSONObject()
        .put("protocolVersion", MCP_PROTOCOL_VERSION)
        .put("capabilities", JSONObject().put("tools", JSONObject()).put("resources", JSONObject()))
        .put("serverInfo", JSONObject().put("name", "freedive-mobile-mcp").put("version", "1.0"))

    private fun toolDefinitions(): JSONArray = JSONArray()
        .put(toolDef("device_status", "Read phone battery, network, screen, and foreground app package.", JSONObject()))
        .put(
            toolDef(
                "list_installed_apps",
                "List launchable Android app names and package IDs (max 60).",
                JSONObject().put("filter", JSONObject().put("type", "string").put("description", "Optional name filter"))
            )
        )
        .put(
            toolDef(
                "search_skills",
                "Search bundled offline mobile Agent Skills for safe step hints (max 5).",
                JSONObject()
                    .put("goal", JSONObject().put("type", "string"))
                    .put("packageName", JSONObject().put("type", "string")),
                required = listOf("goal")
            )
        )
        .put(
            toolDef(
                "plan_mobile_goal",
                "Break a mobile goal into ordered sub-goals with approval flags. Does not execute actions.",
                JSONObject()
                    .put("goal", JSONObject().put("type", "string"))
                    .put("packageName", JSONObject().put("type", "string")),
                required = listOf("goal")
            )
        )
        .put(
            toolDef(
                "propose_action",
                "Create a single approval-gated action preview (open_app, tap, long_press, type, scroll, back). Never executes directly.",
                JSONObject()
                    .put("action", JSONObject().put("type", "string"))
                    .put("target", JSONObject().put("type", "string"))
                    .put("text", JSONObject().put("type", "string")),
                required = listOf("action", "target")
            )
        )
        .put(
            toolDef(
                "memory_save",
                "Save a non-sensitive note in 24-hour auto-expiring memory.",
                JSONObject()
                    .put("key", JSONObject().put("type", "string"))
                    .put("note", JSONObject().put("type", "string")),
                required = listOf("key", "note")
            )
        )
        .put(
            toolDef(
                "memory_recall",
                "Search 24-hour auto-expiring memory notes by optional query.",
                JSONObject().put("query", JSONObject().put("type", "string"))
            )
        )
        .put(
            toolDef(
                "sequential_think",
                "Record one structured reasoning step for multi-step goals (max 12).",
                JSONObject()
                    .put("thought", JSONObject().put("type", "string"))
                    .put("step", JSONObject().put("type", "integer"))
                    .put("nextThoughtNeeded", JSONObject().put("type", "boolean")),
                required = listOf("thought")
            )
        )
        .put(
            toolDef(
                "fetch_url",
                "Fetch a public HTTPS webpage as clean bounded text (24h cache, blocks private IPs).",
                JSONObject().put("url", JSONObject().put("type", "string")),
                required = listOf("url")
            )
        )
        .apply {
            if (driver != null) {
                put(toolDef("read_ui_tree", "Read the active foreground app's privacy-scrubbed Accessibility UI tree.", JSONObject()))
            }
            if (approvalQueue != null) {
                put(
                    toolDef(
                        "get_action_status",
                        "Check approval and verified execution status for a queued requestId.",
                        JSONObject().put("requestId", JSONObject().put("type", "string")),
                        required = listOf("requestId")
                    )
                )
            }
        }

    private fun toolDef(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList()
    ): JSONObject {
        val schema = JSONObject().put("type", "object").put("properties", properties)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", description).put("inputSchema", schema)
    }

    private fun resourceDefinitions(): JSONArray = JSONArray()
        .put(
            JSONObject()
                .put("uri", "freedive://status/device")
                .put("name", "Mobile device status")
                .put("mimeType", "application/json")
        )
        .put(
            JSONObject()
                .put("uri", "freedive://skills/guidelines")
                .put("name", "Freedive safety rules")
                .put("mimeType", "text/plain")
        ).apply {
            if (driver != null) {
                put(
                    JSONObject()
                        .put("uri", "freedive://ui/active")
                        .put("name", "Active UI tree")
                        .put("mimeType", "application/json")
                )
            }
        }

    private fun handleResourceRead(id: Any, params: JSONObject): JSONObject {
        val uri = params.optString("uri")
        val content = when (uri) {
            "freedive://status/device" -> JSONObject()
                .put("uri", uri)
                .put("mimeType", "application/json")
                .put("text", deviceStatusJson(backend.deviceStatus(), driver?.isConnected() == true).toString())
            "freedive://ui/active" -> {
                val bridge = driver ?: return errorResponse(id, -32602, "Unknown resource URI")
                val body = when (val read = bridge.readUiTree()) {
                    is McpUiReadResult.Ok -> read.snapshot.toJsonObject().toString()
                    is McpUiReadResult.Unavailable -> JSONObject().put("error", read.reason).toString()
                }
                JSONObject().put("uri", uri).put("mimeType", "application/json").put("text", body)
            }
            "freedive://skills/guidelines" -> JSONObject()
                .put("uri", uri)
                .put("mimeType", "text/plain")
                .put("text", MCP_BRIDGE_SAFETY_RULES)
            else -> return errorResponse(id, -32602, "Unknown resource URI")
        }
        return okResponse(id, JSONObject().put("contents", JSONArray().put(content)))
    }

    private fun handleToolCall(id: Any, params: JSONObject): JSONObject {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val payload = when (name) {
            "device_status" -> {
                approvalQueue?.recordActivity("device_status", "Read phone status")
                if (driver != null) deviceStatusJson(backend.deviceStatus(), driver.isConnected())
                else statusJson(backend.deviceStatus())
            }
            "list_installed_apps" -> {
                val filter = args.optString("filter").takeIf { it.isNotBlank() }
                val apps = JSONArray()
                for (entry in backend.listInstalledApps(filter)) {
                    apps.put(JSONObject().put("label", entry.label).put("packageName", entry.packageName))
                }
                approvalQueue?.recordActivity("list_installed_apps", "Returned ${apps.length()} app(s)")
                JSONObject().put("apps", apps)
            }
            "search_skills" -> {
                val goal = args.optString("goal").trim()
                if (!goal.isVisibleValue(MAX_GOAL)) return errorResponse(id, -32602, "Invalid goal")
                val pkg = args.optString("packageName").takeIf { it.isNotBlank() && it.isVisibleValue(160) }
                val rules = backend.searchSkills(goal, pkg, MAX_MCP_SKILLS_RETURNED)
                approvalQueue?.recordActivity("search_skills", "Matched ${rules.size} skill(s)")
                JSONObject().put("skills", JSONArray(rules))
            }
            "plan_mobile_goal" -> {
                val goal = args.optString("goal").trim()
                if (!goal.isVisibleValue(MAX_GOAL)) return errorResponse(id, -32602, "Invalid goal")
                val pkg = args.optString("packageName").takeIf { it.isNotBlank() && it.isVisibleValue(160) }
                val skills = backend.searchSkills(goal, pkg, MAX_MCP_SKILLS_RETURNED)
                val plan = buildMobileTaskPlan(goal, skills)
                val steps = JSONArray()
                for (step in plan.steps) {
                    steps.put(
                        JSONObject()
                            .put("index", step.index)
                            .put("kind", step.kind.name)
                            .put("summary", step.summary)
                            .put("requiresApproval", step.requiresApproval)
                            .put("state", step.state.name)
                    )
                }
                approvalQueue?.recordActivity("plan_mobile_goal", "Planned ${plan.steps.size} step(s)")
                JSONObject()
                    .put("goal", plan.goal)
                    .put("progress", plan.progressSummary())
                    .put("skills", JSONArray(plan.matchedSkills))
                    .put("steps", steps)
            }
            "read_ui_tree" -> {
                val bridge = driver ?: return errorResponse(id, -32601, "Unknown tool")
                when (val result = bridge.readUiTree()) {
                    is McpUiReadResult.Ok -> {
                        approvalQueue?.recordActivity("read_ui_tree", "${result.snapshot.packageName} (${result.snapshot.nodes.size} nodes)")
                        result.snapshot.toJsonObject()
                    }
                    is McpUiReadResult.Unavailable -> {
                        approvalQueue?.recordActivity("read_ui_tree", "Unavailable: ${result.reason}")
                        return errorResponse(id, -32001, result.reason)
                    }
                }
            }
            "get_action_status" -> {
                val queue = approvalQueue ?: return errorResponse(id, -32601, "Unknown tool")
                val reqId = args.optString("requestId").trim()
                val found = queue.find(reqId) ?: return errorResponse(id, -32602, "request_not_found")
                found.toStatusJson()
            }
            "propose_action" -> {
                val actionRaw = args.optString("action").trim().lowercase()
                val target = args.optString("target").trim()
                val text = args.optString("text")
                if (driver != null && approvalQueue != null) {
                    val kind = McpActionKind.fromWire(actionRaw)
                        ?: return errorResponse(id, -32602, "Invalid action or target")
                    when (val prep = driver.prepareAction(kind, target, text.takeIf { it.isNotEmpty() })) {
                        is McpPrepareResult.Ready -> prep.request.toStatusJson()
                        is McpPrepareResult.Rejected -> {
                            approvalQueue.recordActivity("propose_rejected", "${kind.wireName}: ${prep.reason}")
                            return errorResponse(id, -32002, prep.reason)
                        }
                    }
                } else {
                    if (actionRaw !in allowedProposedActions || !target.isVisibleValue(MAX_LABEL)) {
                        return errorResponse(id, -32602, "Invalid action or target")
                    }
                    if (actionRaw == "type" && !text.isVisibleValue(MAX_ENTRY)) {
                        return errorResponse(id, -32602, "Invalid text value")
                    }
                    JSONObject()
                        .put("action", actionRaw)
                        .put("target", target)
                        .apply { if (actionRaw == "type") put("text", text) }
                        .put("requiresUserApproval", true)
                        .put("executed", false)
                }
            }
            "memory_save" -> {
                val key = args.optString("key")
                val note = args.optString("note")
                val savedKey = key.trim().lowercase().take(64)
                if (!memory.save(key, note)) return errorResponse(id, -32602, "memory_rejected_or_invalid")
                approvalQueue?.recordActivity("memory_save", "Saved note key=${savedKey.take(32)}")
                JSONObject().put("saved", true).put("key", savedKey)
            }
            "memory_recall" -> {
                val query = args.optString("query")
                val items = JSONArray()
                for ((k, v) in memory.recall(query)) {
                    items.put(JSONObject().put("key", k).put("note", v))
                }
                approvalQueue?.recordActivity("memory_recall", "Returned ${items.length()} note(s)")
                JSONObject().put("notes", items)
            }
            "sequential_think" -> {
                val thought = args.optString("thought")
                if (thought.isBlank()) return errorResponse(id, -32602, "empty_thought")
                val step = args.optInt("step", 1)
                val next = args.optBoolean("nextThoughtNeeded", false)
                val trace = thinking.record(thought, next, step)
                approvalQueue?.recordActivity("sequential_think", "Step ${trace.optInt("step")}")
                trace
            }
            "fetch_url" -> {
                val url = args.optString("url")
                when (val fetched = fetcher.fetch(url)) {
                    is FetchToolResult.Ok -> {
                        approvalQueue?.recordActivity("fetch_url", if (fetched.fromCache) "Cache hit" else "Fetched page")
                        JSONObject()
                            .put("url", fetched.url)
                            .put("fromCache", fetched.fromCache)
                            .put("text", fetched.text)
                    }
                    is FetchToolResult.Error -> {
                        approvalQueue?.recordActivity("fetch_url", "Blocked/failed: ${fetched.reason}")
                        return errorResponse(id, -32003, fetched.reason)
                    }
                }
            }
            else -> return errorResponse(id, -32601, "Unknown tool")
        }
        return okResponse(
            id,
            JSONObject()
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
                .put("isError", false)
        )
    }

    private fun statusJson(status: MobileDeviceStatus): JSONObject = JSONObject()
        .put("batteryPercent", status.batteryPercent)
        .put("charging", status.charging)
        .put("online", status.online)
        .put("screenInteractive", status.screenInteractive)
        .put("foregroundPackage", status.foregroundPackage ?: JSONObject.NULL)

    private fun okResponse(id: Any, result: JSONObject): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)

    private fun errorResponse(id: Any, code: Int, message: String): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
}

// Optional, off-by-default loopback-only HTTP host (127.0.0.1) for on-device MCP clients (e.g. Termux).
// Never binds to 0.0.0.0 and requires an ephemeral Bearer McpPairingToken on every request.
internal class LoopbackMcpHost(
    private val server: LocalMcpServer,
    private val token: McpPairingToken,
    requestedPort: Int = 0
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    @Volatile private var socket: ServerSocket? = null
    private val worker = Executors.newFixedThreadPool(2)
    private var acceptThread: Thread? = null

    val port: Int get() = socket?.localPort ?: -1
    val endpointUrl: String get() = "http://127.0.0.1:$port/mcp"
    private val startPort = requestedPort

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val bound = ServerSocket(startPort, 8, InetAddress.getLoopbackAddress())
        socket = bound
        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    bound.accept()
                } catch (_: SocketException) {
                    break
                }
                try {
                    worker.execute {
                        try {
                            handleConnection(client)
                        } catch (_: Exception) {
                            try {
                                client.close()
                            } catch (_: Exception) {
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    try {
                        client.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }, "freedive-local-mcp").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleConnection(client: Socket) {
        client.use { conn ->
            conn.soTimeout = MCP_SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream())
            val headerBytes = readHeaderBlock(input) ?: return writeHttp(output, 400, "Bad Request", "{}")
            val lines = headerBytes.toString(Charsets.ISO_8859_1).split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return writeHttp(output, 400, "Bad Request", "{}")
            if (requestLine.size < 2 || requestLine[0] != "POST" || requestLine[1] != "/mcp") {
                return writeHttp(output, 404, "Not Found", "{}")
            }
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val auth = headers["authorization"]
            val bearer = if (auth != null && auth.startsWith("Bearer ", ignoreCase = true)) {
                auth.substring(7).trim()
            } else null
            if (!token.matches(bearer)) {
                return writeHttp(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
            }
            val contentLength = headers["content-length"]?.toIntOrNull()
                ?: return writeHttp(output, 411, "Length Required", "{}")
            if (contentLength !in 0..MAX_MCP_REQUEST_BYTES) {
                return writeHttp(output, 413, "Payload Too Large", "{}")
            }
            val body = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(body, read, contentLength - read)
                if (n == -1) return writeHttp(output, 400, "Bad Request", "{}")
                read += n
            }
            val responseJson = server.handle(String(body, Charsets.UTF_8))
            if (responseJson == null) {
                writeHttp(output, 204, "No Content", "")
            } else {
                writeHttp(output, 200, "OK", responseJson)
            }
        }
    }

    private fun readHeaderBlock(input: BufferedInputStream): ByteArray? {
        val buffer = ByteArrayOutputStream()
        var state = 0
        while (buffer.size() < MAX_MCP_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            buffer.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return buffer.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun writeHttp(output: BufferedOutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }

    override fun close() {
        running.set(false)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        worker.shutdownNow()
    }
}
