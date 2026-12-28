package dev.freedive

import android.content.Context
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedModelAndFallbackTest {

    private lateinit var context: Context

    // Deterministic reversible cipher for JVM Robolectric tests (no AndroidKeyStore daemon).
    private val testCipher = object : SavedBlobCipher {
        override fun encrypt(plaintext: ByteArray): String {
            val xored = ByteArray(plaintext.size) { idx -> (plaintext[idx].toInt() xor 0x5A).toByte() }
            return "test:" + Base64.encodeToString(xored, Base64.NO_WRAP)
        }

        override fun decrypt(blob: String): ByteArray? {
            if (!blob.startsWith("test:")) return null
            val raw = Base64.decode(blob.removePrefix("test:"), Base64.NO_WRAP)
            return ByteArray(raw.size) { idx -> (raw[idx].toInt() xor 0x5A).toByte() }
        }
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("saved_models", Context.MODE_PRIVATE).edit().clear().commit()
        SavedModelStore.resetCacheForTests()
        SavedModelStore.cipher = testCipher
        ModelSession.current = null
    }

    @After fun tearDown() {
        ModelSession.current = null
        SavedModelStore.resetCacheForTests()
    }

    @Test fun savedModelStorePersistsSeparateLargePoolsPerProviderAndRestoresActive() {
        val geminiKeys = (1..35).map { "gm-synthetic-$it" }
        val openRouterKeys = (1..38).map { "or-synthetic-$it" }
        val groqKeys = (1..40).map { "gsk-synthetic-$it" }

        val geminiConfig = PlannerConfig(
            ModelProvider.GEMINI.url, "gemini-2.5-flash", geminiKeys.first(),
            provider = ModelProvider.GEMINI, keyPool = ApiKeyPool(geminiKeys)
        )
        val openRouterConfig = PlannerConfig(
            ModelProvider.OPENROUTER.url, "openrouter/free", openRouterKeys.first(),
            provider = ModelProvider.OPENROUTER, keyPool = ApiKeyPool(openRouterKeys)
        )
        val groqConfig = PlannerConfig(
            ModelProvider.GROQ.url, "llama-3.3-70b-versatile", groqKeys.first(),
            provider = ModelProvider.GROQ, keyPool = ApiKeyPool(groqKeys)
        )

        assertTrue(SavedModelStore.save(context, geminiConfig, null, setActive = true))
        assertTrue(SavedModelStore.save(context, openRouterConfig, null, setActive = true))
        assertTrue(SavedModelStore.save(context, groqConfig, null, setActive = true))

        // Verify raw SharedPreferences does NOT contain plaintext API keys.
        val rawPrefs = context.getSharedPreferences("saved_models", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(rawPrefs.contains("gm-synthetic-1"))
        assertFalse(rawPrefs.contains("or-synthetic-1"))
        assertFalse(rawPrefs.contains("gsk-synthetic-1"))

        // Simulate cold app restart by clearing memory cache and active session.
        SavedModelStore.resetCacheForTests()
        ModelSession.current = null

        assertEquals(35, SavedModelStore.keyCount(context, ModelProvider.GEMINI))
        assertEquals(38, SavedModelStore.keyCount(context, ModelProvider.OPENROUTER))
        assertEquals(40, SavedModelStore.keyCount(context, ModelProvider.GROQ))

        val restored = SavedModelStore.restoreIfNeeded(context)
        assertNotNull(restored)
        assertEquals(ModelProvider.GROQ, restored!!.config.provider)
        assertEquals(40, restored.config.keyPool?.size)
        assertEquals("llama-3.3-70b-versatile", restored.config.model)

        // Clearing one provider does not touch the others.
        SavedModelStore.clearProvider(context, ModelProvider.GROQ)
        assertEquals(0, SavedModelStore.keyCount(context, ModelProvider.GROQ))
        assertNull(SavedModelStore.activeProvider(context))
        assertEquals(35, SavedModelStore.keyCount(context, ModelProvider.GEMINI))
        assertEquals(38, SavedModelStore.keyCount(context, ModelProvider.OPENROUTER))
    }

    @Test fun geminiFallbackModelsAndSuggestionsMatchExpectedDefaults() {
        assertEquals("gemini-3.5-flash-lite", ModelProvider.GEMINI.suggestedFreeModel())
        assertEquals("openrouter/free", ModelProvider.OPENROUTER.suggestedFreeModel())
        assertEquals("llama-3.3-70b-versatile", ModelProvider.GROQ.suggestedFreeModel())

        val chain = ModelProvider.GEMINI.fallbackModels("models/gemini-2.5-flash")
        assertEquals("gemini-2.5-flash", chain.first())
        assertTrue(chain.contains("gemini-2.5-flash-lite"))
        assertEquals(chain.size, chain.toSet().size)

        assertEquals(listOf("llama-3.3-70b-versatile"), ModelProvider.GROQ.fallbackModels("llama-3.3-70b-versatile"))
    }

    @Test fun apiKeyPoolTracksPerModel429CooldownSeparatelyFromGlobal401() {
        var now = 10_000L
        val pool = ApiKeyPool(listOf("k1", "k2")) { now }

        pool.recordFailure("k1", 429, "gemini-2.5-flash")
        assertTrue(pool.isCooling("k1", "gemini-2.5-flash"))
        assertFalse(pool.isCooling("k1", "gemini-2.5-flash-lite"))
        assertEquals("k2", pool.nextKey(model = "gemini-2.5-flash"))
        assertEquals("k1", pool.nextKey(model = "gemini-2.5-flash-lite"))

        pool.recordInvalidKey("k2")
        assertTrue(pool.isRejected("k2"))
        assertNull(pool.nextKey(excluded = setOf("k1"), model = "gemini-2.5-flash-lite"))
    }

    @Test fun geminiClientFallsBackAcrossModelsAfterPerModel429AndHandlesInvalidGoogleKey() {
        val pool = ApiKeyPool(listOf("gm-bad", "gm-limited-1", "gm-limited-2"))
        val seenCalls = mutableListOf<Pair<String?, String>>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val auth = req.header("Authorization")
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            val model = JSONObject(buffer.readUtf8()).getString("model")
            seenCalls.add(auth to model)
            val (code, body) = when {
                auth == "Bearer gm-bad" ->
                    400 to """{"error":{"code":400,"status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}"""
                model == "gemini-2.5-flash" ->
                    429 to """{"error":{"code":"rate_limit_exceeded"}}"""
                else ->
                    200 to """{"choices":[{"index":0,"message":{"role":"assistant","content":"[{\"open\":\"SETTINGS\"}]"},"finish_reason":"stop"}]}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val config = PlannerConfig(
            ModelProvider.GEMINI.url, "gemini-2.5-flash", pool.primary,
            provider = ModelProvider.GEMINI, keyPool = pool
        )
        val result = PlannerClient(config, ModelTransport(http)).plan("Open settings")
        assertNull(result.error)
        assertEquals(listOf(ControlStep.Open(Destination.SETTINGS)), result.steps)
        assertTrue(pool.isRejected("gm-bad"))
        assertTrue(seenCalls.any { it.second == "gemini-2.5-flash" })
        assertTrue(seenCalls.any { it.second == "gemini-2.5-flash-lite" && it.first != "Bearer gm-bad" })
    }

    @Test fun geminiSingleKeyFallsBackOn404Or503WithoutStalling() {
        val seenModels = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            val model = JSONObject(buffer.readUtf8()).getString("model")
            seenModels.add(model)
            val (code, body) = when (model) {
                "gemini-2.5-flash" -> 404 to """{"error":{"code":"not_found"}}"""
                "gemini-2.5-flash-lite" -> 503 to """{"error":{"code":"overloaded_error"}}"""
                else -> 200 to """{"choices":[{"index":0,"message":{"role":"assistant","content":"[{\"open\":\"SETTINGS\"}]"},"finish_reason":"stop"}]}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val config = PlannerConfig(
            ModelProvider.GEMINI.url, "gemini-2.5-flash", "gm-single",
            provider = ModelProvider.GEMINI
        )
        val result = PlannerClient(config, ModelTransport(http)).plan("Open settings")
        assertNull(result.error)
        assertEquals(listOf(ControlStep.Open(Destination.SETTINGS)), result.steps)
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-3-flash-preview"), seenModels)
    }

    @Test fun largeGroqPoolCapsAttemptsPerSingleRequest() {
        val keys = (1..40).map { "gsk-key-$it" }
        val pool = ApiKeyPool(keys)
        var attempts = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            attempts++
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("test")
                .body("""{"error":{"code":"rate_limit_exceeded"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val config = PlannerConfig(
            ModelProvider.GROQ.url, "llama-3.3-70b-versatile", pool.primary,
            provider = ModelProvider.GROQ, keyPool = pool
        )
        val result = PlannerClient(config, ModelTransport(http)).plan("Open settings")
        assertEquals(PlannerError.LIMIT, result.error)
        assertEquals(MAX_KEY_ATTEMPTS_PER_REQUEST, attempts)
    }
}
