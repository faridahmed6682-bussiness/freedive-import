package dev.freedive

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
class GroqAndBulkKeysTest {

    @Test fun groqProviderEndpointsKeyRequirementAndModelFilter() {
        assertEquals("https://api.groq.com/openai/v1", ModelProvider.GROQ.url)
        assertTrue(ModelProvider.GROQ.requiresKey)
        assertFalse(PlannerConfig(ModelProvider.GROQ.url, "llama-3.3-70b-versatile", "", provider = ModelProvider.GROQ).isValid)

        val valid = PlannerConfig(
            ModelProvider.GROQ.url, "llama-3.3-70b-versatile", "gsk-synthetic-1", provider = ModelProvider.GROQ
        )
        assertTrue(valid.isValid)
        assertEquals("https://api.groq.com/openai/v1/models", valid.modelsEndpoint.toString())
        assertEquals("https://api.groq.com/openai/v1/chat/completions", valid.endpoint.toString())

        assertTrue(ModelProvider.GROQ.acceptsPlanner("llama-3.3-70b-versatile"))
        assertFalse(ModelProvider.GROQ.acceptsPlanner("whisper-large-v3"))
        assertFalse(ModelProvider.GROQ.acceptsPlanner("whisper-large-v3-turbo"))
        assertFalse(ModelProvider.GROQ.acceptsPlanner("playai-tts"))
        assertFalse(ModelProvider.GROQ.acceptsPlanner("playai-tts-arabic"))
    }

    @Test fun bulkKeyParsingDeduplicatesAndEnforcesLimits() {
        assertEquals(emptyList<String>(), parseBulkApiKeys("   \n , ; \t "))
        assertEquals(ApiKeyParseResult.Empty, parseApiKeyPool(""))

        val parsed = parseBulkApiKeys("gsk-1\r\ngsk-2, gsk-3;gsk-2\tgsk-4  gsk-1")
        assertEquals(listOf("gsk-1", "gsk-2", "gsk-3", "gsk-4"), parsed)

        val poolResult = parseApiKeyPool("gsk-1\ngsk-2") as ApiKeyParseResult.Valid
        assertEquals(2, poolResult.pool.size)
        assertEquals("gsk-1", poolResult.pool.primary)
        assertEquals("gsk-1\ngsk-2", poolResult.pool.joinLines())
        assertFalse(poolResult.pool.toString().contains("gsk-1"))
        assertFalse(poolResult.pool.toString().contains("gsk-2"))

        val fifty = (1..MAX_BULK_API_KEYS).joinToString("\n") { "gsk-key-$it" }
        assertTrue(parseApiKeyPool(fifty) is ApiKeyParseResult.Valid)

        val fiftyOne = (1..(MAX_BULK_API_KEYS + 1)).joinToString("\n") { "gsk-key-$it" }
        assertEquals(ApiKeyParseResult.TooMany, parseApiKeyPool(fiftyOne))

        assertEquals(ApiKeyParseResult.InvalidKey, parseApiKeyPool("gsk-ok\nগোপন-কী"))
        assertEquals(ApiKeyParseResult.InvalidKey, parseApiKeyPool("a".repeat(MAX_API_KEY_LENGTH + 1)))
    }

    @Test fun plannerConfigValidatesKeyPoolConstraints() {
        val pool = ApiKeyPool(listOf("gsk-a", "gsk-b"))
        assertTrue(
            PlannerConfig(
                ModelProvider.GROQ.url, "llama-3.3-70b-versatile", "gsk-a",
                provider = ModelProvider.GROQ, keyPool = pool
            ).isValid
        )
        assertFalse(
            PlannerConfig(
                ModelProvider.GROQ.url, "llama-3.3-70b-versatile", "gsk-wrong",
                provider = ModelProvider.GROQ, keyPool = pool
            ).isValid
        )
        assertFalse(
            PlannerConfig(
                FREE_BASE, "free:zai", "gsk-a",
                provider = ModelProvider.FREE, keyPool = pool
            ).isValid
        )
    }

    @Test fun apiKeyPoolRotatesAndRespectsCooldownsAndRejections() {
        var now = 1_000L
        val pool = ApiKeyPool(listOf("k1", "k2", "k3")) { now }
        assertEquals("k1", pool.nextKey())

        pool.recordFailure("k1", 401)
        assertTrue(pool.isRejected("k1"))
        assertEquals("k2", pool.nextKey())

        pool.recordFailure("k2", 429)
        assertTrue(pool.isCooling("k2"))
        assertEquals("k3", pool.nextKey())

        pool.recordFailure("k3", 402)
        assertTrue(pool.isCooling("k3"))
        assertNull(pool.nextKey(setOf("k1", "k2", "k3")))

        // Advance past 429 cooldown (60s), still inside 402 cooldown (300s).
        now += API_KEY_RATE_LIMIT_COOLDOWN_MS + 1L
        assertFalse(pool.isCooling("k2"))
        assertTrue(pool.isCooling("k3"))
        assertEquals("k2", pool.nextKey())

        pool.recordSuccess("k2")
        assertFalse(pool.isCooling("k2"))
    }

    @Test fun plannerClientRotatesBulkKeysOn429And401AndRebuildsRequestBody() {
        val pool = ApiKeyPool(listOf("gsk-1", "gsk-2", "gsk-3"))
        val seenAuth = mutableListOf<String?>()
        val seenBodies = mutableListOf<String>()
        val responses = ArrayDeque(
            listOf(
                429 to """{"error":{"code":"rate_limit_exceeded"}}""",
                401 to """{"error":{"code":"invalid_api_key"}}""",
                200 to """{"choices":[{"index":0,"message":{"role":"assistant","content":"[{\"open\":\"SETTINGS\"}]"},"finish_reason":"stop"}]}"""
            )
        )
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seenAuth.add(req.header("Authorization"))
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            seenBodies.add(buffer.readUtf8())
            val (code, body) = responses.removeFirst()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val config = PlannerConfig(
            ModelProvider.GROQ.url, "llama-3.3-70b-versatile", pool.primary,
            provider = ModelProvider.GROQ, keyPool = pool
        )
        val result = PlannerClient(config, ModelTransport(http)).plan("Open settings")
        assertNull(result.error)
        assertEquals(listOf(ControlStep.Open(Destination.SETTINGS)), result.steps)
        assertEquals(listOf("Bearer gsk-1", "Bearer gsk-2", "Bearer gsk-3"), seenAuth)
        assertEquals(3, seenBodies.size)
        assertEquals(seenBodies[0], seenBodies[1])
        assertEquals(seenBodies[1], seenBodies[2])
        assertTrue(pool.isCooling("gsk-1"))
        assertTrue(pool.isRejected("gsk-2"))
        assertFalse(pool.isCooling("gsk-3"))
    }

    @Test fun plannerClientRotatesBulkKeysOnListModelsAndFiltersAudio() {
        val pool = ApiKeyPool(listOf("gsk-bad", "gsk-quota", "gsk-good"))
        val seenAuth = mutableListOf<String?>()
        val responses = ArrayDeque(
            listOf(
                401 to """{"error":{"code":"invalid_api_key"}}""",
                402 to """{"error":{"code":"insufficient_quota"}}""",
                200 to """{"data":[{"id":"llama-3.3-70b-versatile"},{"id":"whisper-large-v3"},{"id":"playai-tts"}]}"""
            )
        )
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seenAuth.add(req.header("Authorization"))
            val (code, body) = responses.removeFirst()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val config = PlannerConfig(
            ModelProvider.GROQ.url, "", pool.primary,
            provider = ModelProvider.GROQ, keyPool = pool
        )
        val catalog = PlannerClient(config, ModelTransport(http)).listModels()
        assertNull(catalog.error)
        assertEquals(listOf("Bearer gsk-bad", "Bearer gsk-quota", "Bearer gsk-good"), seenAuth)
        assertEquals(listOf("llama-3.3-70b-versatile"), catalog.models.map { it.id })
    }

    @Test fun plannerClientDoesNotRotateOn500OrInputLimit402() {
        for ((code, body, expected) in listOf(
            Triple(500, """{"error":{"code":"server_error"}}""", PlannerError.TEMPORARY),
            Triple(402, """{"error":{"metadata":{"reason":"weight_exceeds_budget"}}}""", PlannerError.INPUT_LIMIT)
        )) {
            val pool = ApiKeyPool(listOf("gsk-1", "gsk-2"))
            var attempts = 0
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                attempts++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("test")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            val config = PlannerConfig(
                ModelProvider.GROQ.url, "llama-3.3-70b-versatile", pool.primary,
                provider = ModelProvider.GROQ, keyPool = pool
            )
            val result = PlannerClient(config, ModelTransport(http)).plan("Open settings")
            assertEquals(expected, result.error)
            assertEquals(1, attempts)
        }
    }

    @Test fun plannerClientCancelPreventsRotationToNextKey() {
        val pool = ApiKeyPool(listOf("gsk-1", "gsk-2"))
        var attempts = 0
        lateinit var client: PlannerClient
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            attempts++
            client.cancel()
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
        client = PlannerClient(config, ModelTransport(http))
        val result = client.plan("Open settings")
        assertEquals(PlannerError.CANCELLED, result.error)
        assertEquals(1, attempts)
    }

    @Test fun customModelStringsMatchBetweenDefaultAndZhCn() {
        fun stringKeys(path: String): Set<String> {
            val file = listOf(File(path), File("../$path")).firstOrNull { it.exists() }
            assertNotNull("Missing $path", file)
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            return (0 until nodes.length)
                .map { nodes.item(it).attributes.getNamedItem("name").nodeValue }
                .toSet()
        }
        val en = stringKeys("src/main/res/values/custom_model.xml")
        val zh = stringKeys("src/main/res/values-zh-rCN/custom_model.xml")
        assertEquals(en, zh)
    }
}
