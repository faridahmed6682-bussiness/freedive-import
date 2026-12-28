package dev.freedive

import android.app.Activity
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.widget.Button
import androidx.core.content.edit
import java.io.IOException
import java.math.BigDecimal
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

/**
 * Free models: provider keys stay on the Website Builder server and never
 * reach this app. The app only holds its own visitor pairing id, minted by
 * the server (POST /api/auth/visitor-session, same path DivePilot uses),
 * stored Keystore-encrypted and never logged. Completions go to
 * POST /api/free/chat/completions with model "free:<laneId>" and the
 * x-nexus-pairing header. Text only: no screenshot is ever sent.
 */
internal data class FreeLane(val id: String, val label: String) {
    val model get() = "free:$id"
}

// Same lanes and order as DivePilot's ServerFreeClient; caution lanes last.
internal val FREE_LANES = listOf(
    FreeLane("zai", "Z.ai GLM"),
    FreeLane("freeai", "FreeAI"),
    FreeLane("bazaarlink", "BazaarLink"),
    FreeLane("aihorde", "AI Horde"),
    FreeLane("sealion", "SEA-LION"),
    FreeLane("kilo", "Kilo"),
    FreeLane("xkiro", "xKiro"),
    FreeLane("agnes", "Agnes"),
    FreeLane("nara", "NaraRouter")
)

internal const val FREE_ORIGIN = "https://website-builder-agent-1vp3.onrender.com"
internal const val FREE_BASE = "$FREE_ORIGIN/api/free"

// Render free tier can take 30-60s to wake; DivePilot uses read 60 / call 75.
internal const val FREE_CONNECT_TIMEOUT_S = 15L
internal const val FREE_READ_TIMEOUT_S = 60L
internal const val FREE_CALL_TIMEOUT_S = 75L

// A lane that answers with an HTTP error fails over to the next lane while
// this much of the planner budget remains. No retry after a dispatched
// request fails in flight (timeout / connection loss): it may already have
// been processed, so the error is reported instead of spending twice.
internal const val FREE_FAILOVER_BUDGET_MS = 75_000L
internal const val FREE_MIN_LANE_MS = 4_000L

internal fun freeLaneReadTimeoutMs(elapsedMs: Long): Long? {
    val remaining = FREE_FAILOVER_BUDGET_MS - elapsedMs
    return if (remaining < FREE_MIN_LANE_MS) null else minOf(FREE_READ_TIMEOUT_S * 1000, remaining)
}

// Minting is rate-limited by the server; back off instead of hammering it.
internal fun freeMintBackoffMs(failures: Int): Long = when {
    failures <= 0 -> 0L
    failures == 1 -> 30_000L
    failures == 2 -> 120_000L
    else -> 600_000L
}

internal fun PlannerConfig.isFreeModel() = provider == ModelProvider.FREE

internal fun freeModelConfig() = PlannerConfig(
    FREE_BASE, FREE_LANES.first().model, provider = ModelProvider.FREE,
    catalogImages = ImageSupport.UNSUPPORTED
)

/** Visitor pairing id. A credential: never log it or put it in toString. */
internal class FreePairing(private val value: String) {
    fun headerValue() = value
    override fun toString() = "FreePairing(redacted)"
}

internal class FreeModelFailure(message: String) : IOException(message)

private const val PREFS = "free_models"
private const val KEY_ALIAS = "freedive_free_pairing"
private const val PREF_PAIRING = "pairing_enc"
private const val PREF_MINT_FAILURES = "mint_failures"
private const val PREF_MINT_LAST_MS = "mint_last_ms"

private val pairingLock = Any()

@Volatile private var memoryPairing: FreePairing? = null

private fun freeHttpClient(interceptor: Interceptor? = null) = OkHttpClient.Builder()
    .connectTimeout(FREE_CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
    .readTimeout(FREE_READ_TIMEOUT_S, TimeUnit.SECONDS)
    .writeTimeout(FREE_CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
    .callTimeout(FREE_CALL_TIMEOUT_S, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .apply { if (interceptor != null) addInterceptor(interceptor) }
    .build()

private val pairingClient by lazy { freeHttpClient() }

private fun secretKey(): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
        KeyGenParameterSpec.Builder(
            KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
    )
    return generator.generateKey()
}

private fun loadPairing(context: Context): FreePairing? {
    memoryPairing?.let { return it }
    val blob = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(PREF_PAIRING, null) ?: return null
    return try {
        val parts = blob.split(":", limit = 2)
        if (parts.size != 2) return null
        val (iv, ciphertext) = parts
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, secretKey(),
            GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))
        )
        FreePairing(String(cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)), Charsets.UTF_8))
            .also { memoryPairing = it }
    } catch (_: Exception) {
        null
    }
}

private fun savePairing(context: Context, pairing: FreePairing) {
    memoryPairing = pairing
    try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(
                cipher.doFinal(pairing.headerValue().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
            )
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(PREF_PAIRING, blob)
        }
    } catch (_: Exception) {
        // Keystore unavailable: keep the pairing in memory only, never plaintext.
    }
}

private fun clearPairing(context: Context) {
    memoryPairing = null
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { remove(PREF_PAIRING) }
}

/** Triple(registered, revoked, isOwner), or null when unreachable (keep pairing). */
private fun checkPairing(pairing: FreePairing): Triple<Boolean, Boolean, Boolean>? = try {
    val request = Request.Builder().url("$FREE_ORIGIN/api/auth/me")
        .header("x-nexus-pairing", pairing.headerValue()).get().build()
    pairingClient.newCall(request).execute().use { response ->
        if (response.code !in 200..299) null else {
            val bytes = response.body.byteStream().boundedBytes(16 * 1024) ?: return@use null
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            Triple(
                json.optBoolean("registered", false),
                json.optBoolean("revoked", false),
                json.optBoolean("isOwner", false)
            )
        }
    }
} catch (_: Exception) {
    null
}

private fun mintPairing(context: Context): FreePairing {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val failures = prefs.getInt(PREF_MINT_FAILURES, 0)
    val lastMs = prefs.getLong(PREF_MINT_LAST_MS, 0L)
    val elapsedMs = System.currentTimeMillis() - lastMs
    val waitMs = if (elapsedMs < 0L) 0L else freeMintBackoffMs(failures) - elapsedMs
    if (waitMs > 0) throw FreeModelFailure("free pairing backoff")
    prefs.edit { putLong(PREF_MINT_LAST_MS, System.currentTimeMillis()) }
    try {
        val request = Request.Builder().url("$FREE_ORIGIN/api/auth/visitor-session")
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val pairing = pairingClient.newCall(request).execute().use { response ->
            if (response.code !in 200..299) throw FreeModelFailure("visitor pairing HTTP ${response.code}")
            val bytes = response.body.byteStream().boundedBytes(16 * 1024)
                ?: throw FreeModelFailure("pairing reply too large")
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            // A visitor mint must never hand back owner access.
            if (json.optBoolean("isOwner", false)) throw FreeModelFailure("owner pairing refused")
            val id = json.optString("pairingId")
            if (id.isBlank()) throw FreeModelFailure("no pairing id")
            FreePairing(id)
        }
        prefs.edit { putInt(PREF_MINT_FAILURES, 0) }
        savePairing(context, pairing)
        return pairing
    } catch (failure: Exception) {
        prefs.edit { putInt(PREF_MINT_FAILURES, failures + 1) }
        throw failure
    }
}

/** Blocking; call on a background thread. Reuses a stored visitor pairing. */
internal fun ensureFreePairing(context: Context): FreePairing = synchronized(pairingLock) {
    val stored = loadPairing(context)
    if (stored != null) {
        val check = checkPairing(stored)
        if (check == null) return stored
        val (registered, revoked, isOwner) = check
        if (registered && !revoked && !isOwner) return stored
        clearPairing(context)
    }
    mintPairing(context)
}

/** Wake the sleeping Render server so the first turn is not the cold start. */
internal fun wakeFreeServer() {
    Thread {
        try {
            val request = Request.Builder().url("$FREE_ORIGIN/api/free-tier/status").get().build()
            pairingClient.newCall(request).execute().use { /* wake only; discard body */ }
        } catch (_: Exception) {
            // Wake is best-effort; the pairing mint also wakes the server.
        }
    }.start()
}

/**
 * Rewrite a planner request body for one free lane: set the lane model,
 * force a single JSON reply (server lanes do not stream), and strip every
 * image part so a screenshot can never reach a free provider.
 */
internal fun freeLaneBody(body: ByteArray, lane: FreeLane): ByteArray {
    val json = JSONObject(String(body, Charsets.UTF_8))
    json.put("model", lane.model)
    json.put("stream", false)
    json.remove("stream_options")
    val messages = json.optJSONArray("messages") ?: return json.toString().toByteArray(Charsets.UTF_8)
    for (index in 0 until messages.length()) {
        val message = messages.optJSONObject(index) ?: continue
        val content = message.optJSONArray("content") ?: continue
        val textOnly = JSONArray()
        for (part in 0 until content.length()) {
            val item = content.optJSONObject(part) ?: continue
            val type = item.optString("type")
            if (type == "image_url" || type == "input_image" || item.has("image_url")) continue
            textOnly.put(item)
        }
        message.put("content", textOnly)
    }
    return json.toString().toByteArray(Charsets.UTF_8)
}

internal fun freeRequestAllowed(url: okhttp3.HttpUrl): Boolean =
    url.isHttps && url.host == "website-builder-agent-1vp3.onrender.com" && url.port == 443 &&
        url.encodedPath.startsWith("/api/free/")

/**
 * Adds the pairing header and fails over across lanes on HTTP errors.
 * The pairing header is only ever sent to the one free-model origin.
 */
internal class FreeLaneInterceptor(
    private val pairing: () -> FreePairing?,
    private val remint: () -> FreePairing?,
    private val health: FreeLaneHealth = FreeLaneHealth()
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (!freeRequestAllowed(original.url)) return chain.proceed(original)
        val body = original.body ?: return chain.proceed(
            original.newBuilder().removeHeader("Authorization")
                .apply { pairing()?.let { header("x-nexus-pairing", it.headerValue()) } }.build()
        )
        val buffer = Buffer()
        body.writeTo(buffer)
        val payload = buffer.readByteArray()
        val startedMs = System.currentTimeMillis()
        var reminted = false
        var last: Response? = null
        for (lane in health.orderedLanes(FREE_LANES)) {
            if (chain.call().isCanceled()) {
                last?.close()
                throw IOException("cancelled")
            }
            val readMs = freeLaneReadTimeoutMs(System.currentTimeMillis() - startedMs) ?: break
            val request = original.newBuilder()
                .removeHeader("Authorization")
                .header("Accept", "application/json")
                .apply { pairing()?.let { header("x-nexus-pairing", it.headerValue()) } }
                .post(freeLaneBody(payload, lane).toRequestBody("application/json".toMediaType()))
                .build()
            val laneStartedMs = System.currentTimeMillis()
            // An IOException here means the dispatched request may already have
            // been processed: report it, never retry it on another lane.
            val response = try {
                chain.withReadTimeout(readMs.toInt(), TimeUnit.MILLISECONDS).proceed(request)
            } catch (io: IOException) {
                last?.close()
                throw io
            }
            if (response.code == 200) {
                health.recordSuccess(lane.id, System.currentTimeMillis() - laneStartedMs)
                last?.close()
                return response
            }
            if (response.code == 401 && !reminted) {
                // Pairing rejected before any processing: mint once, same lane.
                reminted = true
                response.close()
                val refreshed = remint()
                if (refreshed != null) {
                    if (chain.call().isCanceled()) throw IOException("cancelled")
                    val retryReadMs = freeLaneReadTimeoutMs(System.currentTimeMillis() - startedMs) ?: break
                    val retryStartedMs = System.currentTimeMillis()
                    val retry = chain.withReadTimeout(retryReadMs.toInt(), TimeUnit.MILLISECONDS)
                        .proceed(request.newBuilder()
                            .header("x-nexus-pairing", refreshed.headerValue())
                            .build())
                    if (retry.code == 200) {
                        health.recordSuccess(lane.id, System.currentTimeMillis() - retryStartedMs)
                        last?.close()
                        return retry
                    }
                    health.recordHttpFailure(lane.id, retry.code)
                    last?.close()
                    last = retry
                    continue
                }
                throw FreeModelFailure("visitor pairing rejected")
            }
            health.recordHttpFailure(lane.id, response.code)
            last?.close()
            last = response
        }
        return last ?: throw FreeModelFailure("free lanes unavailable")
    }
}

private fun buildFreeModelSession(context: Context): Pair<ModelSession, ModelTransport> {
    wakeFreeServer()
    val appContext = context.applicationContext
    ensureFreePairing(appContext)
    val interceptor = FreeLaneInterceptor(
        pairing = { loadPairing(appContext) },
        remint = {
            synchronized(pairingLock) {
                clearPairing(appContext)
                try {
                    mintPairing(appContext)
                } catch (_: Exception) {
                    null
                }
            }
        },
        health = FreeLaneHealth.shared
    )
    val transport = ModelTransport(freeHttpClient(interceptor))
    val session = ModelSession(
        freeModelConfig(), TokenRates(BigDecimal.ZERO, BigDecimal.ZERO), transport
    )
    return session to transport
}

internal fun freeModelSession(context: Context): ModelSession = buildFreeModelSession(context).first

/**
 * "Free models" row for the Choose a model page, built with the same
 * option() helper, colours and arrow as every other row. Selecting it only
 * connects the model; per-session screen consent stays exactly as it was.
 */
internal fun ControlViews.freeModelsOption(onDone: (Boolean) -> Unit): Button {
    val activity = context as Activity
    val appContext = activity.applicationContext
    return option(
        R.string.free_models, R.string.free_models_detail,
        R.drawable.model_route, R.drawable.model_next, R.id.login_free
    ).apply {
        setOnClickListener {
            isEnabled = false
            text = itemText(R.string.free_models, context.getString(R.string.free_models_waiting))
            Thread {
                val created = try {
                    buildFreeModelSession(appContext)
                } catch (_: Exception) {
                    null
                }
                activity.runOnUiThread {
                    if (activity.isDestroyed || activity.isFinishing || !isAttachedToWindow) {
                        created?.second?.close()
                        return@runOnUiThread
                    }
                    if (created != null) {
                        ModelSession.current = created.first
                        onDone(true)
                    } else {
                        onDone(false)
                    }
                }
            }.start()
        }
    }
}
