package dev.freedive

import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

// Public identifiers for the Nexus Agent 6682 GitHub App (RFC 8628 Device Flow).
// No private key or client secret is ever embedded in the app.
internal object NexusGitHubApp {
    const val NAME = "Nexus Agent 6682"
    const val CLIENT_ID = "Iv23lid1qkcWPNTlkqsU"
    const val APP_ID = 5883196L
    const val SLUG = "nexus-agent-6682"
    const val INSTALL_URL = "https://github.com/apps/$SLUG"
    const val DEVICE_CODE_URL = "https://github.com/login/device/code"
    const val TOKEN_URL = "https://github.com/login/oauth/access_token"
}

private const val DEVICE_FLOW_MAX_BYTES = 32 * 1024
private const val DEVICE_FLOW_GRANT = "urn:ietf:params:oauth:grant-type:device_code"

internal class GitHubDeviceChallenge(
    private val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int
) {
    fun deviceCodeValue(): String = deviceCode
    override fun toString(): String =
        "GitHubDeviceChallenge(userCode=$userCode, uri=$verificationUri, expiresIn=${expiresInSeconds}s, code=redacted)"
}

internal sealed class GitHubDevicePollResult {
    data class Authorized(
        private val accessToken: String,
        val expiresInSeconds: Int? = null
    ) : GitHubDevicePollResult() {
        fun tokenValue(): String = accessToken
        override fun toString(): String = "Authorized(token=redacted, expiresIn=$expiresInSeconds)"
    }

    data object Cancelled : GitHubDevicePollResult()
    data object Expired : GitHubDevicePollResult()
    data object Denied : GitHubDevicePollResult()
    data class Failed(val reason: String) : GitHubDevicePollResult()
}

internal fun isAllowedGitHubAuthUrl(url: String): Boolean =
    url.startsWith("https://github.com/") && url.none { it.isWhitespace() || it.code < 32 }

private fun JSONObject.optStringOrEmpty(key: String): String =
    if (!has(key) || isNull(key)) "" else optString(key, "")

internal class GitHubDeviceFlowClient(
    private val client: OkHttpClient = defaultDeviceFlowClient(),
    private val deviceCodeUrl: String = NexusGitHubApp.DEVICE_CODE_URL,
    private val tokenUrl: String = NexusGitHubApp.TOKEN_URL,
    private val clientId: String = NexusGitHubApp.CLIENT_ID,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    fun requestChallenge(): GitHubDeviceChallenge? {
        val form = "client_id=${encode(clientId)}"
        val json = postForm(deviceCodeUrl, form) ?: return null
        val deviceCode = json.optStringOrEmpty("device_code")
        val userCode = json.optStringOrEmpty("user_code")
        val uri = json.optStringOrEmpty("verification_uri")
        if (deviceCode.isBlank() || userCode.isBlank() || !isAllowedGitHubAuthUrl(uri)) return null
        val expiresIn = json.optInt("expires_in", 900).coerceIn(30, 1800)
        val interval = json.optInt("interval", 5).coerceIn(1, 60)
        return GitHubDeviceChallenge(deviceCode, userCode, uri, expiresIn, interval)
    }

    fun awaitAuthorization(
        challenge: GitHubDeviceChallenge,
        cancelled: AtomicBoolean,
        onStatus: ((Int) -> Unit)? = null
    ): GitHubDevicePollResult {
        var intervalSec = challenge.intervalSeconds
        val deadlineMs = clockMs() + challenge.expiresInSeconds * 1000L
        val form = "client_id=${encode(clientId)}" +
            "&device_code=${encode(challenge.deviceCodeValue())}" +
            "&grant_type=${encode(DEVICE_FLOW_GRANT)}"

        while (!cancelled.get()) {
            val remainingMs = deadlineMs - clockMs()
            if (remainingMs <= 0L) return GitHubDevicePollResult.Expired
            onStatus?.invoke((remainingMs / 1000L).toInt())
            try {
                sleepMs(minOf(intervalSec * 1000L, remainingMs))
            } catch (_: InterruptedException) {
                return GitHubDevicePollResult.Cancelled
            }
            if (cancelled.get()) return GitHubDevicePollResult.Cancelled

            val json = postForm(tokenUrl, form) ?: return GitHubDevicePollResult.Failed("network")
            val accessToken = json.optStringOrEmpty("access_token")
            if (accessToken.isNotBlank()) {
                val expiresIn = if (json.has("expires_in") && !json.isNull("expires_in")) json.optInt("expires_in") else null
                return GitHubDevicePollResult.Authorized(accessToken, expiresIn)
            }
            when (val error = json.optStringOrEmpty("error")) {
                "authorization_pending" -> continue
                "slow_down" -> {
                    val suggested = json.optInt("interval", 0)
                    intervalSec = if (suggested > intervalSec) suggested else (intervalSec + 5)
                    intervalSec = intervalSec.coerceAtMost(60)
                }
                "expired_token" -> return GitHubDevicePollResult.Expired
                "access_denied" -> return GitHubDevicePollResult.Denied
                "" -> return GitHubDevicePollResult.Failed("invalid_reply")
                else -> return GitHubDevicePollResult.Failed(error)
            }
        }
        return GitHubDevicePollResult.Cancelled
    }

    private fun postForm(url: String, form: String): JSONObject? = try {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(form.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        client.newCall(req).execute().use { res ->
            if (res.code !in 200..299) return@use null
            val bytes = res.body.byteStream().boundedBytes(DEVICE_FLOW_MAX_BYTES) ?: return@use null
            JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        }
    } catch (_: Exception) {
        null
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}

private fun defaultDeviceFlowClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(10, TimeUnit.SECONDS)
    .callTimeout(20, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()
