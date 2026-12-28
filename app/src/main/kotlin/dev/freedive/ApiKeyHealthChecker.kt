package dev.freedive

import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Request

private const val HEALTH_CHECK_COOLDOWN_MS = 5 * 60_000L
private const val HEALTH_CHECK_TIMEOUT_S = 5L
private const val HEALTH_CHECK_THREADS = 4

internal data class KeyHealthProgress(
    val running: Boolean,
    val checked: Int,
    val total: Int,
    val summary: ApiKeyHealthSummary
)

internal object ApiKeyHealthChecker {
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicLong()
    private val lastCheckedAt = WeakHashMap<ApiKeyPool, Long>()
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(HEALTH_CHECK_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(HEALTH_CHECK_TIMEOUT_S, TimeUnit.SECONDS)
            .writeTimeout(HEALTH_CHECK_TIMEOUT_S, TimeUnit.SECONDS)
            .callTimeout(HEALTH_CHECK_TIMEOUT_S + 2, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal fun classifyResponse(provider: ModelProvider, httpCode: Int, errorBody: String?): ApiKeyHealth {
        if (httpCode == 200) return ApiKeyHealth.ACTIVE
        if (httpCode == 401) return ApiKeyHealth.INVALID
        if (httpCode == 429) return ApiKeyHealth.LIMITED
        if (httpCode == 402) return ApiKeyHealth.QUOTA
        if (provider == ModelProvider.GEMINI && httpCode == 400 && !errorBody.isNullOrEmpty()) {
            val info = runCatching {
                val json = checkedObject(errorBody)
                val err = json.optJSONObject("error")
                val code = err?.optString("code")?.takeIf { it.isNotEmpty() }
                val reason = err?.optJSONArray("details")?.let { details ->
                    (0 until details.length()).firstNotNullOfOrNull { idx ->
                        details.optJSONObject(idx)?.optString("reason")?.takeIf { it.isNotEmpty() }
                    }
                }
                reason == "API_KEY_INVALID" ||
                    code.equals("API_KEY_INVALID", ignoreCase = true) ||
                    code.equals("invalid_api_key", ignoreCase = true)
            }.getOrDefault(false)
            if (info) return ApiKeyHealth.INVALID
        }
        return ApiKeyHealth.UNKNOWN
    }

    fun checkIfNeeded(
        session: ModelSession? = ModelSession.current,
        force: Boolean = false,
        onProgress: ((KeyHealthProgress) -> Unit)? = null
    ) {
        val current = session ?: return
        val config = current.config
        if (config.account != null || !config.provider.requiresKey) return
        val pool = config.keyPool ?: return
        val endpoint = config.modelsEndpoint ?: return
        val now = System.currentTimeMillis()
        synchronized(this) {
            val prev = lastCheckedAt[pool] ?: 0L
            if (!force && now - prev < HEALTH_CHECK_COOLDOWN_MS) {
                val summary = pool.healthSummary()
                onProgress?.invoke(KeyHealthProgress(false, summary.total, summary.total, summary))
                return
            }
            lastCheckedAt[pool] = now
        }
        checkPool(config.provider, endpoint.toString(), pool, httpClient, onProgress)
    }

    internal fun checkPool(
        provider: ModelProvider,
        modelsUrl: String,
        pool: ApiKeyPool,
        client: OkHttpClient = httpClient,
        onProgress: ((KeyHealthProgress) -> Unit)? = null,
        runOnMain: Boolean = true
    ) {
        val gen = generation.incrementAndGet()
        val keys = pool.allKeys()
        val total = keys.size
        val done = AtomicInteger(0)

        fun emit(running: Boolean) {
            val progress = KeyHealthProgress(running, done.get(), total, pool.healthSummary())
            if (onProgress == null) return
            if (runOnMain && Looper.myLooper() != Looper.getMainLooper()) {
                main.post { if (generation.get() == gen) onProgress(progress) }
            } else {
                onProgress(progress)
            }
        }

        emit(running = true)
        val executor = Executors.newFixedThreadPool(minOf(HEALTH_CHECK_THREADS, maxOf(1, total)))
        for (key in keys) {
            executor.execute {
                if (generation.get() != gen) return@execute
                val status = probeSingleKey(client, provider, modelsUrl, key)
                if (generation.get() == gen) {
                    if (status != ApiKeyHealth.UNKNOWN) pool.recordHealth(key, status)
                    val finished = done.incrementAndGet()
                    emit(running = finished < total)
                }
            }
        }
        executor.shutdown()
    }

    internal fun probeSingleKey(
        client: OkHttpClient,
        provider: ModelProvider,
        modelsUrl: String,
        key: String
    ): ApiKeyHealth {
        val request = Request.Builder()
            .url(modelsUrl)
            .header("Accept", "application/json")
            .header("Accept-Encoding", "identity")
            .header("Authorization", "Bearer $key")
            .apply {
                if (provider == ModelProvider.ANTHROPIC) header("anthropic-version", "2023-06-01")
            }
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val errorText = if (response.code == 400 && provider == ModelProvider.GEMINI) {
                    runCatching {
                        response.body.byteStream().boundedBytes(16 * 1024)
                            ?.decodeToString(throwOnInvalidSequence = true)
                    }.getOrNull()
                } else null
                classifyResponse(provider, response.code, errorText)
            }
        } catch (_: IOException) {
            ApiKeyHealth.UNKNOWN
        } catch (_: RuntimeException) {
            ApiKeyHealth.UNKNOWN
        }
    }

    fun cancel() {
        generation.incrementAndGet()
    }
}
