package dev.freedive

import java.io.IOException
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
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric supplies the platform org.json that the body rewrite relies on.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FreeModelsTest {
    @Test fun freeProviderIsSeparateWithOneFixedOriginAndNoKey() {
        val config = freeModelConfig()
        assertEquals(ModelProvider.FREE, config.provider)
        assertTrue(config.isValid)
        assertTrue(config.isFreeModel())
        assertEquals("", config.token)
        assertFalse(ModelProvider.FREE.requiresKey)
        assertEquals(
            "https://website-builder-agent-1vp3.onrender.com/api/free/chat/completions",
            config.endpoint.toString()
        )
        // No other origin, and no token can ever ride along.
        assertFalse(PlannerConfig("https://other.example/api/free", "free:zai",
            provider = ModelProvider.FREE).isValid)
        assertFalse(PlannerConfig(FREE_BASE, "free:zai", "synthetic-token",
            provider = ModelProvider.FREE).isValid)
        assertFalse(config.toString().contains("pairing"))
    }

    @Test fun freeLanesAreTextOnlyWithLiveAndEarlyPlanningClosed() {
        val config = freeModelConfig()
        assertEquals(ImageSupport.UNSUPPORTED, config.imageSupport)
        // Even a catalog claiming image support cannot enable it.
        assertEquals(
            ImageSupport.UNSUPPORTED,
            ModelProvider.FREE.imageSupport("free:zai", ImageSupport.SUPPORTED)
        )
        assertFalse(config.supportsVision)
        assertFalse(config.isRealtime)
        assertFalse(config.supportsLiveVideo)
        assertFalse(config.supportsEarlyPlanning)
    }

    @Test fun requestBodyForALaneHasNoImageAndDoesNotStream() {
        val body = """{"model":"free:zai","stream":true,"stream_options":{"include_usage":true},
            "messages":[{"role":"user","content":[
                {"type":"text","text":"hello"},
                {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AAAA"}},
                {"type":"input_image","image_url":"data:image/png;base64,BBBB"}]}]}"""
            .toByteArray(Charsets.UTF_8)
        val rewritten = String(freeLaneBody(body, FREE_LANES[1]), Charsets.UTF_8)
        assertFalse(rewritten.contains("image_url"))
        assertFalse(rewritten.contains("input_image"))
        assertFalse(rewritten.contains("base64"))
        val json = JSONObject(rewritten)
        assertEquals("free:freeai", json.getString("model"))
        assertFalse(json.getBoolean("stream"))
        assertFalse(json.has("stream_options"))
        val content = json.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(1, content.length())
        assertEquals("hello", content.getJSONObject(0).getString("text"))
    }

    @Test fun lanesFailOverInOrderOnHttpErrors() {
        val seen = mutableListOf<String>()
        val chain = FakeChain(listOf(429, 503, 200)) { request ->
            seen += JSONObject(requestBodyText(request)).getString("model")
            assertEquals("synthetic-pairing", request.header("x-nexus-pairing"))
            assertNull(request.header("Authorization"))
        }
        val response = FreeLaneInterceptor({ FreePairing("synthetic-pairing") }, { null })
            .intercept(chain)
        assertEquals(200, response.code)
        assertEquals(listOf("free:zai", "free:freeai", "free:bazaarlink"), seen)
    }

    @Test fun dispatchedFailureIsNotRetriedOnAnotherLane() {
        var attempts = 0
        val chain = FakeChain(emptyList()) { attempts++ }
        chain.failure = IOException("read timed out")
        try {
            FreeLaneInterceptor({ FreePairing("synthetic-pairing") }, { null }).intercept(chain)
            fail("expected IOException")
        } catch (_: IOException) {
            assertEquals(1, attempts)
        }
    }

    @Test fun pairingHeaderNeverLeavesTheFreeOrigin() {
        var header: String? = "unset"
        val chain = FakeChain(listOf(200), url = "https://other.example/v1/chat/completions") {
            header = it.header("x-nexus-pairing")
        }
        FreeLaneInterceptor({ FreePairing("synthetic-pairing") }, { null }).intercept(chain)
        assertNull(header)
        assertTrue(freeRequestAllowed(
            okhttp3.HttpUrl.Builder().scheme("https")
                .host("website-builder-agent-1vp3.onrender.com")
                .addPathSegments("api/free/chat/completions").build()
        ))
        assertFalse(freeRequestAllowed(
            okhttp3.HttpUrl.Builder().scheme("https").host("other.example")
                .addPathSegments("api/free/chat/completions").build()
        ))
    }

    @Test fun pairingToStringIsRedactedAndMintBacksOff() {
        assertFalse(FreePairing("synthetic-pairing").toString().contains("synthetic"))
        assertEquals(0L, freeMintBackoffMs(0))
        assertTrue(freeMintBackoffMs(1) in 1..60_000L)
        assertTrue(freeMintBackoffMs(2) > freeMintBackoffMs(1))
        assertTrue(freeMintBackoffMs(9) > freeMintBackoffMs(2))
    }

    @Test fun laneBudgetLeavesRoomToFailOver() {
        assertEquals(FREE_READ_TIMEOUT_S * 1000, freeLaneReadTimeoutMs(0))
        assertNull(freeLaneReadTimeoutMs(FREE_FAILOVER_BUDGET_MS))
        assertNull(freeLaneReadTimeoutMs(FREE_FAILOVER_BUDGET_MS - FREE_MIN_LANE_MS + 1))
        assertEquals(
            FREE_MIN_LANE_MS,
            freeLaneReadTimeoutMs(FREE_FAILOVER_BUDGET_MS - FREE_MIN_LANE_MS)
        )
    }

    private fun requestBodyText(request: Request): String {
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        return buffer.readUtf8()
    }

    private class FakeChain(
        private val codes: List<Int>,
        url: String = "$FREE_BASE/chat/completions",
        private val onRequest: (Request) -> Unit
    ) : Interceptor.Chain {
        var failure: IOException? = null
        private var index = 0
        private val initial = Request.Builder().url(url)
            .header("Authorization", "Bearer synthetic")
            .post("""{"model":"free:zai","stream":true,"messages":[]}"""
                .toRequestBody("application/json".toMediaType()))
            .build()

        override fun request(): Request = initial
        override fun proceed(request: Request): Response {
            onRequest(request)
            failure?.let { throw it }
            val code = codes[index++]
            return Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("test")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }
        override fun connection() = null
        override fun call(): Call = okhttp3.OkHttpClient().newCall(initial)
        override fun connectTimeoutMillis() = 0
        override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun readTimeoutMillis() = 0
        override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun writeTimeoutMillis() = 0
        override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
    }
}
