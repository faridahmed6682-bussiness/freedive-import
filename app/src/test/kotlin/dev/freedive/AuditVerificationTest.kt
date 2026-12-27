package dev.freedive

import java.io.File
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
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
class AuditVerificationTest {

    private fun bundledAssetFile(): File {
        val candidates = listOf(
            File("src/main/assets/skills/bundled-skills.json"),
            File("app/src/main/assets/skills/bundled-skills.json")
        )
        return candidates.first { it.isFile }
    }

    @Test fun bundledSkillsAssetParsesAllRulesAndSelectsSafeTopFive() {
        val json = bundledAssetFile().readText(Charsets.UTF_8)
        val rules = parseBundledSkills(json)
        assertTrue("Expected bundled rules to load", rules.isNotEmpty())
        assertEquals(2225, rules.size)

        val excluded = setOf("sk_cur_585f3c32", "sk_5848010f", "sk_f5a88a43", "sk_fe2e97dc")
        assertTrue(rules.none { it.id in excluded })

        val queries = listOf(
            Triple("send a photo", "com.whatsapp", true),
            Triple("ছবি পাঠাও", "com.whatsapp", false),
            Triple("search product", "com.daraz.android", true),
            Triple("search video", "com.google.android.youtube", true),
            Triple("send money", "com.bKash.customerapp", false)
        )
        var matchedAny = 0
        for ((goal, pkg, required) in queries) {
            val picked = BundledSkills.select(rules, goal, pkg, 5)
            assertTrue("Expected <= 5 hints for $goal ($pkg)", picked.size <= 5)
            if (required) assertTrue("Expected hints for $goal ($pkg)", picked.isNotEmpty())
            if (picked.isNotEmpty()) matchedAny++
            for (hint in picked) {
                assertFalse("takeover leaked: $hint", hint.contains("takeover", ignoreCase = true))
                assertFalse("placeholder leaked: $hint", hint.contains("{in:"))
                assertFalse("element id leaked: $hint", hint.contains("e#"))
                assertFalse("NO_CHANGE leaked: $hint", hint.contains("NO_CHANGE"))
            }
        }
        assertTrue("Expected at least 3 asset queries to match", matchedAny >= 3)
    }

    @Test fun freeLaneRemintsOnceOn401AndFailsOverIfRetryFails() {
        var currentPairing = "synthetic-old"
        var remints = 0
        val seen = mutableListOf<Pair<String, String?>>()
        val chain = ScriptedChain(listOf(401, 503, 200)) { req ->
            seen += JSONObject(bodyUtf8(req)).getString("model") to req.header("x-nexus-pairing")
        }
        val response = FreeLaneInterceptor(
            pairing = { FreePairing(currentPairing) },
            remint = {
                remints++
                currentPairing = "synthetic-fresh"
                FreePairing(currentPairing)
            }
        ).intercept(chain)

        assertEquals(200, response.code)
        assertEquals(1, remints)
        assertEquals(
            listOf(
                "free:zai" to "synthetic-old",
                "free:zai" to "synthetic-fresh",
                "free:freeai" to "synthetic-fresh"
            ),
            seen
        )
    }

    @Test fun freeModelSessionStartsWithScreenshotsOffAndStripsMultiTurnImages() {
        val session = ModelSession(freeModelConfig(), null)
        assertEquals(ScreenAccess.GOAL, session.access)
        assertFalse(session.config.supportsVision)
        assertEquals(ImageSupport.UNSUPPORTED, session.config.imageSupport)

        val payload = """
            {"model":"free:zai","stream":true,"messages":[
                {"role":"system","content":"rules"},
                {"role":"user","content":[
                    {"type":"text","text":"turn 1"},
                    {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,ONE"}}
                ]},
                {"role":"assistant","content":"ok"},
                {"role":"user","content":[
                    {"type":"input_text","text":"turn 2"},
                    {"type":"input_image","image_url":"data:image/png;base64,TWO"}
                ]}
            ]}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val out = String(freeLaneBody(payload, FREE_LANES.last()), Charsets.UTF_8)
        assertFalse(out.contains("image_url"))
        assertFalse(out.contains("input_image"))
        assertFalse(out.contains("base64"))
        assertTrue(out.contains("turn 1"))
        assertTrue(out.contains("turn 2"))
        assertEquals("free:nara", JSONObject(out).getString("model"))
        assertFalse(JSONObject(out).getBoolean("stream"))
    }

    @Test fun plannerInputAcceptsUnicodeWordsAdjacentToAsciiVetoTokens() {
        val labels = listOf("Search", "Filter", "Sort")
        val pt = "Qual opção serve para filtrar estes itens?"
        assertNull(plannerInputError(pt, labels))
        val vi = "Type thủy into Search"
        assertNull(plannerInputError(vi, labels))
    }

    @Test fun unicodeOrdinalAndTimingPatternsMatchAccentedAndSymbolTokens() {
        assertEquals(1, "open the 1º result".itemPosition())
        assertEquals(2, "open the 2ª item".itemPosition())
        assertEquals(1, "abre el 1º resultado".itemPosition())
        assertTrue("tap Next mañana".hasTimingCondition())
        assertTrue("tap Next después".hasTimingCondition())
        assertTrue("tap Next après".hasTimingCondition())
        assertTrue("tap Next später".hasTimingCondition())
    }

    @Test fun freeLaneRetryUsesRefreshedPairingDirectlyAndRespectsCancellation() {
        var requests = 0
        val seenHeaders = mutableListOf<String?>()
        val chain = ScriptedChain(listOf(401, 200)) { req ->
            requests++
            seenHeaders += req.header("x-nexus-pairing")
        }
        val response = FreeLaneInterceptor(
            pairing = { if (requests == 0) FreePairing("synthetic-old") else null },
            remint = { FreePairing("synthetic-refreshed") }
        ).intercept(chain)
        assertEquals(200, response.code)
        assertEquals(listOf("synthetic-old", "synthetic-refreshed"), seenHeaders)

        var canceledRequests = 0
        val cancelChain = ScriptedChain(listOf(401, 200)) { canceledRequests++ }
        var threwCancel = false
        try {
            FreeLaneInterceptor(
                pairing = { FreePairing("synthetic-old") },
                remint = {
                    cancelChain.sharedCall.cancel()
                    FreePairing("synthetic-refreshed")
                }
            ).intercept(cancelChain)
        } catch (e: java.io.IOException) {
            threwCancel = e.message == "cancelled"
        }
        assertTrue("Expected cancelled IOException on 401 retry", threwCancel)
        assertEquals(1, canceledRequests)
    }

    @Test fun browserSignInRespondsWithUtf8Charset() {
        val message = "返回 Freedive 继续"
        BrowserSignIn().use { server ->
            val port = server.callback.substringAfter("://127.0.0.1:").substringBefore('/').toInt()
            var received = ""
            val client = Thread {
                java.net.Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 3000
                    val out = socket.getOutputStream()
                    out.write("GET /auth/callback?state=st1&code=code123 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    received = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }
            client.start()
            val login = server.await("st1", message)
            client.join(3000)
            assertEquals("code123", login?.code)
            assertTrue("Missing UTF-8 charset header: $received", received.contains("Content-Type: text/plain; charset=utf-8"))
            assertTrue("Missing UTF-8 body text: $received", received.endsWith(message))
        }
    }

    private fun bodyUtf8(request: Request): String {
        val buf = okio.Buffer()
        request.body!!.writeTo(buf)
        return buf.readUtf8()
    }

    private class ScriptedChain(
        private val statuses: List<Int>,
        private val onRequest: (Request) -> Unit
    ) : Interceptor.Chain {
        private var index = 0
        private val req = Request.Builder()
            .url("$FREE_BASE/chat/completions")
            .post("""{"model":"free:zai","stream":true,"messages":[]}"""
                .toRequestBody("application/json".toMediaType()))
            .build()
        val sharedCall: Call = okhttp3.OkHttpClient().newCall(req)

        override fun request(): Request = req
        override fun proceed(request: Request): Response {
            onRequest(request)
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(statuses[index++])
                .message("test")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }

        override fun connection() = null
        override fun call(): Call = sharedCall
        override fun connectTimeoutMillis() = 0
        override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun readTimeoutMillis() = 0
        override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun writeTimeoutMillis() = 0
        override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
    }
}
