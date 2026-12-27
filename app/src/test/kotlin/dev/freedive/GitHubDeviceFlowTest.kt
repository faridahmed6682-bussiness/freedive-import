package dev.freedive

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
class GitHubDeviceFlowTest {

    private fun jsonResponse(req: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test fun nexusGitHubAppConstantsAndAuthUrlGuard() {
        assertEquals("Iv23lid1qkcWPNTlkqsU", NexusGitHubApp.CLIENT_ID)
        assertEquals(5883196L, NexusGitHubApp.APP_ID)
        assertEquals("nexus-agent-6682", NexusGitHubApp.SLUG)
        assertEquals("https://github.com/apps/nexus-agent-6682", NexusGitHubApp.INSTALL_URL)

        assertTrue(isAllowedGitHubAuthUrl("https://github.com/login/device"))
        assertTrue(isAllowedGitHubAuthUrl("https://github.com/apps/nexus-agent-6682"))
        assertFalse(isAllowedGitHubAuthUrl("http://github.com/login/device"))
        assertFalse(isAllowedGitHubAuthUrl("https://evil.example.com/login/device"))
        assertFalse(isAllowedGitHubAuthUrl("javascript:alert(1)"))
    }

    @Test fun requestChallengeRedactsDeviceCodeAndRejectsUnsafeUri() {
        var reply = """{"device_code":"dev_secret_123","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900,"interval":5}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            jsonResponse(chain.request(), 200, reply)
        }.build()

        val client = GitHubDeviceFlowClient(http)
        val challenge = client.requestChallenge()
        assertNotNull(challenge)
        assertEquals("ABCD-1234", challenge?.userCode)
        assertEquals("https://github.com/login/device", challenge?.verificationUri)
        assertEquals(900, challenge?.expiresInSeconds)
        assertEquals(5, challenge?.intervalSeconds)
        assertEquals("dev_secret_123", challenge?.deviceCodeValue())
        assertFalse(challenge.toString().contains("dev_secret_123"))

        reply = """{"device_code":"dev_secret_123","user_code":"ABCD-1234","verification_uri":"https://evil.example.com/login","expires_in":900,"interval":5}"""
        assertNull(client.requestChallenge())
    }

    @Test fun awaitAuthorizationHandlesPendingSlowDownAndRedactsToken() {
        val step = AtomicInteger(0)
        val sleeps = mutableListOf<Long>()
        val nowMs = AtomicLong(0L)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = when (step.getAndIncrement()) {
                0 -> """{"error":"authorization_pending"}"""
                1 -> """{"error":"slow_down"}"""
                else -> """{"access_token":"ghu_synthetic_secret","expires_in":28800}"""
            }
            jsonResponse(chain.request(), 200, body)
        }.build()

        val challenge = GitHubDeviceChallenge(
            deviceCode = "dev_code",
            userCode = "WXYZ-5678",
            verificationUri = "https://github.com/login/device",
            expiresInSeconds = 120,
            intervalSeconds = 5
        )
        val statuses = mutableListOf<Int>()
        val result = GitHubDeviceFlowClient(
            client = http,
            sleepMs = { ms ->
                sleeps.add(ms)
                nowMs.addAndGet(ms)
            },
            clockMs = { nowMs.get() }
        ).awaitAuthorization(challenge, AtomicBoolean(false), statuses::add)

        assertTrue(result is GitHubDevicePollResult.Authorized)
        val authorized = result as GitHubDevicePollResult.Authorized
        assertEquals("ghu_synthetic_secret", authorized.tokenValue())
        assertEquals(28800, authorized.expiresInSeconds)
        assertFalse(authorized.toString().contains("ghu_synthetic_secret"))
        assertEquals(listOf(5000L, 5000L, 10000L), sleeps)
        assertEquals(3, statuses.size)
    }

    @Test fun awaitAuthorizationHandlesDeniedExpiredAndCancelled() {
        val challenge = GitHubDeviceChallenge(
            deviceCode = "dev_code",
            userCode = "WXYZ-5678",
            verificationUri = "https://github.com/login/device",
            expiresInSeconds = 60,
            intervalSeconds = 5
        )

        val deniedHttp = OkHttpClient.Builder().addInterceptor { chain ->
            jsonResponse(chain.request(), 200, """{"error":"access_denied"}""")
        }.build()
        assertEquals(
            GitHubDevicePollResult.Denied,
            GitHubDeviceFlowClient(deniedHttp, sleepMs = {}).awaitAuthorization(challenge, AtomicBoolean(false))
        )

        val expiredHttp = OkHttpClient.Builder().addInterceptor { chain ->
            jsonResponse(chain.request(), 200, """{"error":"expired_token"}""")
        }.build()
        assertEquals(
            GitHubDevicePollResult.Expired,
            GitHubDeviceFlowClient(expiredHttp, sleepMs = {}).awaitAuthorization(challenge, AtomicBoolean(false))
        )

        val neverCalledHttp = OkHttpClient.Builder().addInterceptor { chain ->
            throw AssertionError("Should not poll after cancellation: ${chain.request().url}")
        }.build()
        assertEquals(
            GitHubDevicePollResult.Cancelled,
            GitHubDeviceFlowClient(neverCalledHttp, sleepMs = {}).awaitAuthorization(challenge, AtomicBoolean(true))
        )
    }

    @Test fun listAccessibleReposMergesAndDeduplicatesUserAndInstallationRepos() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val (code, body) = when (path) {
                "/user/repos" -> 200 to """[
                    {"full_name":"octocat/freedive"},
                    {"full_name":"octocat/shared-lib"},
                    {"full_name":"../invalid"}
                ]"""
                "/user/installations" -> 200 to """{"installations":[{"id":42},{"id":-1}]}"""
                "/user/installations/42/repositories" -> 200 to """{"repositories":[
                    {"full_name":"octocat/shared-lib"},
                    {"full_name":"acme/nexus-demo"}
                ]}"""
                else -> 404 to "{}"
            }
            jsonResponse(chain.request(), code, body)
        }.build()

        val repos = GitHubSyncClient(http).listAccessibleRepos("ghu_synthetic_token")
        assertEquals(
            listOf("octocat/freedive", "octocat/shared-lib", "acme/nexus-demo"),
            repos
        )
    }
}
