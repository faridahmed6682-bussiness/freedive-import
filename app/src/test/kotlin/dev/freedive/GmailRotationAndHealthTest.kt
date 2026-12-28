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
class GmailRotationAndHealthTest {

    private lateinit var context: Context

    private val testCipher = object : SavedBlobCipher {
        override fun encrypt(plaintext: ByteArray): String {
            val xored = ByteArray(plaintext.size) { idx -> (plaintext[idx].toInt() xor 0x3C).toByte() }
            return "test:" + Base64.encodeToString(xored, Base64.NO_WRAP)
        }

        override fun decrypt(blob: String): ByteArray? {
            if (!blob.startsWith("test:")) return null
            val raw = Base64.decode(blob.removePrefix("test:"), Base64.NO_WRAP)
            return ByteArray(raw.size) { idx -> (raw[idx].toInt() xor 0x3C).toByte() }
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
        ApiKeyHealthChecker.cancel()
        ModelSession.current = null
        SavedModelStore.resetCacheForTests()
    }

    @Test fun interleaveAccountKeysRotatesBySlotAcrossTenGmailAccounts() {
        val groups = (1..10).map { g ->
            AccountKeyGroup("gmail$g@example.com", listOf("g${g}_k1", "g${g}_k2", "g${g}_k3"))
        }
        val interleaved = interleaveAccountKeys(groups, listOf("extra_1", "g1_k1"))
        val expected = buildList {
            for (slot in 1..3) {
                for (g in 1..10) add("g${g}_k$slot")
            }
            add("extra_1")
        }
        assertEquals(expected, interleaved)
        assertFalse(groups.first().toString().contains("g1_k1"))
    }

    @Test fun apiKeyPoolPrefersVerifiedActiveKeysAndSkipsInvalidAndLimited() {
        val pool = ApiKeyPool(listOf("unknown_1", "bad_1", "limited_1", "active_1", "active_2"))
        pool.recordHealth("bad_1", ApiKeyHealth.INVALID)
        pool.recordHealth("limited_1", ApiKeyHealth.LIMITED)
        pool.recordHealth("active_1", ApiKeyHealth.ACTIVE)
        pool.recordHealth("active_2", ApiKeyHealth.ACTIVE)

        assertEquals("active_1", pool.nextKey())
        assertEquals("active_2", pool.nextKey())
        assertEquals("active_1", pool.nextKey())

        // Once all ACTIVE keys are excluded, UNKNOWN can be used, never INVALID or LIMITED.
        assertEquals("unknown_1", pool.nextKey(excluded = setOf("active_1", "active_2")))
        assertNull(pool.nextKey(excluded = setOf("active_1", "active_2", "unknown_1")))

        val summary = pool.healthSummary()
        assertEquals(5, summary.total)
        assertEquals(2, summary.active)
        assertEquals(1, summary.limited)
        assertEquals(1, summary.invalid)
        assertEquals(1, summary.unknown)
    }

    @Test fun savedModelStoreEncryptsGmailGroupsAndRestoresInterleavedOrderAndAutoTier() {
        val g1 = AccountKeyGroup("first@example.com", listOf("gm-1a", "gm-1b"))
        val g2 = AccountKeyGroup("second@example.com", listOf("gm-2a", "gm-2b"))
        val interleaved = interleaveAccountKeys(listOf(g1, g2))
        val pool = ApiKeyPool(interleaved)
        val config = PlannerConfig(
            ModelProvider.GEMINI.url, GEMINI_CHAT_DEFAULT_MODEL, pool.primary,
            provider = ModelProvider.GEMINI, keyPool = pool, autoGeminiTier = true
        )
        assertTrue(
            SavedModelStore.save(
                context, config, null, setActive = true,
                accountGroups = listOf(g1, g2), extraKeys = emptyList()
            )
        )

        val raw = context.getSharedPreferences("saved_models", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(raw.contains("first@example.com"))
        assertFalse(raw.contains("gm-1a"))
        assertFalse(raw.contains("gm-2b"))

        SavedModelStore.resetCacheForTests()
        ModelSession.current = null

        val restored = SavedModelStore.restoreIfNeeded(context)
        assertNotNull(restored)
        assertTrue(restored!!.config.autoGeminiTier)
        assertEquals(listOf("gm-1a", "gm-2a", "gm-1b", "gm-2b"), restored.config.keyPool?.allKeys())

        val entry = SavedModelStore.loadProvider(context, ModelProvider.GEMINI)
        assertEquals(2, entry?.accountGroups?.size)
        assertEquals("first@example.com", entry?.accountGroups?.get(0)?.label)
        assertEquals("second@example.com", entry?.accountGroups?.get(1)?.label)
    }

    @Test fun healthCheckerClassifiesResponsesAndLeaves500Unknown() {
        assertEquals(ApiKeyHealth.ACTIVE, ApiKeyHealthChecker.classifyResponse(ModelProvider.GEMINI, 200, null))
        assertEquals(ApiKeyHealth.INVALID, ApiKeyHealthChecker.classifyResponse(ModelProvider.GEMINI, 401, null))
        assertEquals(ApiKeyHealth.LIMITED, ApiKeyHealthChecker.classifyResponse(ModelProvider.GEMINI, 429, null))
        assertEquals(ApiKeyHealth.QUOTA, ApiKeyHealthChecker.classifyResponse(ModelProvider.GEMINI, 402, null))
        assertEquals(
            ApiKeyHealth.INVALID,
            ApiKeyHealthChecker.classifyResponse(
                ModelProvider.GEMINI,
                400,
                """{"error":{"code":400,"details":[{"reason":"API_KEY_INVALID"}]}}"""
            )
        )
        assertEquals(ApiKeyHealth.UNKNOWN, ApiKeyHealthChecker.classifyResponse(ModelProvider.GEMINI, 500, null))
    }

    @Test fun geminiAutoTierRoutesChatToFlashLiteAndStrongTasksToHeliumThenHydrogen() {
        assertFalse(isStrongTask("হাই কেমন আছো", null))
        assertTrue(isStrongTask("Fix this Kotlin bug and audit the code", null))
        assertTrue(isStrongTask("একটু কোড সমাধান দাও", null))

        val chatChain = ModelProvider.GEMINI.fallbackModels(
            GEMINI_CHAT_DEFAULT_MODEL, autoTier = true, strongTask = false
        )
        assertEquals("gemini-3.5-flash-lite", chatChain.first())
        assertTrue(chatChain.contains("gemini-2.5-flash-lite"))

        val strongChain = ModelProvider.GEMINI.fallbackModels(
            GEMINI_CHAT_DEFAULT_MODEL, autoTier = true, strongTask = true
        )
        assertEquals("gemini-helium", strongChain[0])
        assertEquals("gemini-4-hydrogen", strongChain[1])

        val seenModels = mutableListOf<String>()
        val config = PlannerConfig(
            ModelProvider.GEMINI.url, GEMINI_CHAT_DEFAULT_MODEL, "gm-key-1",
            provider = ModelProvider.GEMINI, autoGeminiTier = true
        )
        val strongTurn = AgentTurn(
            goal = "Compare and analyze Kotlin code architecture",
            screen = null,
            history = emptyList(),
            applications = emptyList(),
            chatOnly = true
        )
        val strongReply = """{"choices":[{"index":0,"message":{"role":"assistant","content":"{\"answer\":\"Okay\"}"},"finish_reason":"stop"}]}"""
        val strongHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            val model = JSONObject(buffer.readUtf8()).getString("model")
            seenModels.add(model)
            val (code, body) = when (model) {
                "gemini-helium" -> 404 to """{"error":{"code":"not_found"}}"""
                else -> 200 to strongReply
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val result = PlannerClient(config, ModelTransport(strongHttp)).next(strongTurn)
        assertNull(result.error)
        assertEquals(listOf("gemini-helium", "gemini-4-hydrogen"), seenModels)

        val chatSeen = mutableListOf<String>()
        val chatTurn = strongTurn.copy(goal = "hi how are you")
        val chatHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            chatSeen.add(JSONObject(buffer.readUtf8()).getString("model"))
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("test")
                .body(strongReply.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val chatResult = PlannerClient(config, ModelTransport(chatHttp)).next(chatTurn)
        assertNull(chatResult.error)
        assertEquals(listOf("gemini-3.5-flash-lite"), chatSeen)
    }
}
