package dev.freedive

import android.content.Context
import androidx.core.content.edit
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// OAuth 2.0 Authorization Code + PKCE for hosted MCP servers that support
// dynamic client registration (Notion: https://mcp.notion.com, verified
// against its /.well-known/oauth-authorization-server metadata).
// Public client (token_endpoint_auth_method=none): no client secret exists,
// so nothing secret ships in the APK. Access/refresh tokens stay in memory
// only, like every other MCP Hub token; only the non-secret client_id from
// dynamic registration is persisted so re-connects reuse the same client.

internal const val NOTION_MCP_URL = "https://mcp.notion.com/mcp"
internal const val NOTION_OAUTH_AUTHORIZE = "https://mcp.notion.com/authorize"
internal const val NOTION_OAUTH_TOKEN = "https://mcp.notion.com/token"
internal const val NOTION_OAUTH_REGISTER = "https://mcp.notion.com/register"
internal const val NOTION_OAUTH_REDIRECT = "dev.freedive.control:/oauth/notion"

// Google Workspace MCP: owner's own Google Cloud Android client (package
// dev.freedive.control + release SHA-1, project freedive-519107, marked
// "Use this client for an AI-powered agent"). Sign-in uses Play Services
// AuthorizationClient (the supported Android-client path; Google rejects
// custom-scheme redirects for Android clients), so no Client ID/secret or
// URL/API field exists in the app. Connect scope is read-only Gmail search.
// Sending uses a separate just-in-time gmail.send authorization, requested
// only after the user approves the exact email in chat (see GmailSend.kt),
// so the search token is never send-capable. No modify/delete scope.
internal const val GOOGLE_MCP_GMAIL_URL = "https://gmailmcp.googleapis.com/mcp/v1self"
internal val GOOGLE_OAUTH_SCOPES = listOf(
    "https://www.googleapis.com/auth/gmail.readonly"
)
internal const val GOOGLE_SEND_SCOPE = "https://www.googleapis.com/auth/gmail.send"

internal data class McpOAuthTokens(
    val accessToken: String,
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L
) {
    override fun toString(): String = "McpOAuthTokens(expiresAtMs=$expiresAtMs, tokens=redacted)"
}

internal class PendingMcpOAuth(
    val preset: McpConnectorPreset,
    val clientId: String,
    val codeVerifier: String,
    val state: String,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs - createdAtMs > 10 * 60 * 1000L

    override fun toString(): String = "PendingMcpOAuth(${preset.name}, verifier=redacted)"
}

internal object McpOAuthStore {
    @Volatile var pending: PendingMcpOAuth? = null
    private val refreshTokens = HashMap<McpConnectorPreset, String>()
    private val clientIds = HashMap<McpConnectorPreset, String>()

    @Synchronized
    fun putRefresh(preset: McpConnectorPreset, token: String) {
        if (token.isNotBlank()) refreshTokens[preset] = token
    }

    @Synchronized
    fun refresh(preset: McpConnectorPreset): String = refreshTokens[preset].orEmpty()

    @Synchronized
    fun clear(preset: McpConnectorPreset) {
        refreshTokens.remove(preset)
        if (pending?.preset == preset) pending = null
    }

    @Synchronized
    fun clientId(context: Context, preset: McpConnectorPreset): String {
        clientIds[preset]?.let { return it }
        val saved = context.getSharedPreferences("mcp_oauth", Context.MODE_PRIVATE)
            .getString("client_${preset.name}", "").orEmpty()
        if (saved.isNotBlank()) clientIds[preset] = saved
        return saved
    }

    @Synchronized
    fun saveClientId(context: Context, preset: McpConnectorPreset, clientId: String) {
        if (clientId.isBlank()) return
        clientIds[preset] = clientId
        context.getSharedPreferences("mcp_oauth", Context.MODE_PRIVATE)
            .edit { putString("client_${preset.name}", clientId) }
    }
}

internal fun base64Url(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun pkceChallenge(verifier: String): String =
    base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

internal fun randomUrlSafe(bytes: Int = 32): String =
    base64Url(ByteArray(bytes).also { SecureRandom().nextBytes(it) })

internal fun notionAuthorizeUrl(clientId: String, state: String, codeChallenge: String): String {
    fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
    return NOTION_OAUTH_AUTHORIZE +
        "?response_type=code" +
        "&client_id=${enc(clientId)}" +
        "&redirect_uri=${enc(NOTION_OAUTH_REDIRECT)}" +
        "&state=${enc(state)}" +
        "&code_challenge=${enc(codeChallenge)}" +
        "&code_challenge_method=S256" +
        "&scope=${enc("default")}" +
        "&resource=${enc(NOTION_MCP_URL)}"
}

// Minimal flat-JSON string/number field reader so OAuth parsing stays
// unit-testable on the JVM (org.json is a stub there).
internal fun jsonStringField(json: String, field: String): String? {
    val match = Regex(""""${Regex.escape(field)}"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(json)
        ?: return null
    val raw = match.groupValues[1]
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val ch = raw[i]
        if (ch == '\\' && i + 1 < raw.length) {
            when (val esc = raw[i + 1]) {
                '"', '\\', '/' -> { out.append(esc); i += 2 }
                'b' -> { out.append('\b'); i += 2 }
                'f' -> { out.append('\u000C'); i += 2 }
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'u' -> {
                    val hex = if (i + 6 <= raw.length) raw.substring(i + 2, i + 6).toIntOrNull(16) else null
                    if (hex != null) {
                        out.append(hex.toChar())
                        i += 6
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                else -> { out.append(esc); i += 2 }
            }
        } else {
            out.append(ch)
            i++
        }
    }
    return out.toString()
}

internal fun jsonLongField(json: String, field: String): Long? =
    Regex(""""${Regex.escape(field)}"\s*:\s*(\d+)""").find(json)?.groupValues?.get(1)?.toLongOrNull()

internal fun parseOAuthTokens(json: String, nowMs: Long = System.currentTimeMillis()): McpOAuthTokens? {
    val access = jsonStringField(json, "access_token")?.takeIf { it.isNotBlank() } ?: return null
    val expiresInSec = jsonLongField(json, "expires_in") ?: 3600L
    return McpOAuthTokens(
        accessToken = access,
        refreshToken = jsonStringField(json, "refresh_token").orEmpty(),
        expiresAtMs = nowMs + expiresInSec.coerceIn(60L, 86_400L) * 1000L
    )
}

internal class McpOAuthClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) {
    // Dynamic client registration (RFC 7591), public client, PKCE only.
    fun registerNotionClient(): String? {
        val body = """{"client_name":"Freedive","redirect_uris":["$NOTION_OAUTH_REDIRECT"],""" +
            """"grant_types":["authorization_code","refresh_token"],""" +
            """"response_types":["code"],"token_endpoint_auth_method":"none","scope":"default"}"""
        val req = Request.Builder()
            .url(NOTION_OAUTH_REGISTER)
            .header("Accept", "application/json")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { res ->
                if (res.code !in 200..299) return@use null
                val bytes = res.body.byteStream().boundedBytes(16_384) ?: return@use null
                val text = bytes.decodeToString(throwOnInvalidSequence = false)
                jsonStringField(text, "client_id")?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun exchangeNotionCode(clientId: String, code: String, codeVerifier: String): McpOAuthTokens? {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", NOTION_OAUTH_REDIRECT)
            .add("client_id", clientId)
            .add("code_verifier", codeVerifier)
            .add("resource", NOTION_MCP_URL)
            .build()
        return tokenRequest(form)
    }

    fun refreshNotion(clientId: String, refreshToken: String): McpOAuthTokens? {
        if (clientId.isBlank() || refreshToken.isBlank()) return null
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", clientId)
            .add("resource", NOTION_MCP_URL)
            .build()
        return tokenRequest(form)
    }

    private fun tokenRequest(form: FormBody): McpOAuthTokens? {
        val req = Request.Builder()
            .url(NOTION_OAUTH_TOKEN)
            .header("Accept", "application/json")
            .post(form)
            .build()
        return try {
            client.newCall(req).execute().use { res ->
                if (res.code !in 200..299) return@use null
                val bytes = res.body.byteStream().boundedBytes(16_384) ?: return@use null
                parseOAuthTokens(bytes.decodeToString(throwOnInvalidSequence = false))
            }
        } catch (_: Exception) {
            null
        }
    }
}
