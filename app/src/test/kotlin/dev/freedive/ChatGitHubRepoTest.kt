package dev.freedive

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatGitHubRepoTest {

    @Before fun setup() {
        ChatRepoBindings.resetForTest()
        McpSessionStore.github = GitHubSessionState()
    }

    @After fun teardown() {
        ChatRepoBindings.resetForTest()
        McpSessionStore.github = GitHubSessionState()
    }

    @Test fun repoNameAndPathValidatorsEnforceSafety() {
        assertTrue(isValidNewRepoName("my-android-app"))
        assertTrue(isValidNewRepoName("demo_v1.2"))
        assertFalse(isValidNewRepoName(""))
        assertFalse(isValidNewRepoName(".."))
        assertFalse(isValidNewRepoName(".hidden"))
        assertFalse(isValidNewRepoName("repo.git"))
        assertFalse(isValidNewRepoName("bad/name"))

        assertTrue(isValidGitHubFilePath("index.html"))
        assertTrue(isValidGitHubFilePath("src/main/App.kt"))
        assertFalse(isValidGitHubFilePath("/etc/passwd"))
        assertFalse(isValidGitHubFilePath("../secret.txt"))
        assertFalse(isValidGitHubFilePath(".git/config"))
        assertFalse(isValidGitHubFilePath("dir\\file.txt"))
        assertFalse(isValidGitHubFilePath("a?b=1"))
        assertFalse(isValidGitHubFilePath("a//b.kt"))
    }

    @Test fun bindingsStayIsolatedPerChatAndPrivateChatsAreEphemeral() {
        val repoA = ChatRepoBinding("octocat/repo-a", "main")
        val repoB = ChatRepoBinding("octocat/repo-b", "dev")

        assertTrue(ChatRepoBindings.set("chat-1", repoA, privateChat = false))
        assertEquals(repoA, ChatRepoBindings.get("chat-1", privateChat = false))
        assertNull(ChatRepoBindings.get("chat-2", privateChat = false))

        assertTrue(ChatRepoBindings.set("chat-2", repoB, privateChat = false))
        assertEquals(repoA, ChatRepoBindings.get("chat-1", privateChat = false))
        assertEquals(repoB, ChatRepoBindings.get("chat-2", privateChat = false))

        assertTrue(ChatRepoBindings.set("priv-1", repoA, privateChat = true))
        assertEquals(repoA, ChatRepoBindings.get("priv-1", privateChat = true))
        assertNull(ChatRepoBindings.get("priv-1", privateChat = false))
        ChatRepoBindings.clearEphemeral("priv-1")
        assertNull(ChatRepoBindings.get("priv-1", privateChat = true))
    }

    @Test fun proposalValidatorBlocksCrossRepoTraversalAndSecrets() {
        val bound = ChatRepoBinding("octocat/my-app", "main")
        val validPush = AgentAction.GitHubWrite("octocat/my-app", "src/index.html", "Add page", "<h1>Hi</h1>", delete = false)
        assertNull(validateGitHubProposalForChat(validPush, bound))

        assertEquals("no_repo_bound", validateGitHubProposalForChat(validPush, null))
        assertEquals("repo_out_of_scope", validateGitHubProposalForChat(validPush.copy(repo = "octocat/other-app"), bound))
        assertEquals("invalid_path", validateGitHubProposalForChat(validPush.copy(path = "../evil.sh"), bound))
        assertEquals(
            "secret_detected",
            validateGitHubProposalForChat(validPush.copy(content = "const k = 'ghp_1234567890abcdefghij12345'"), bound)
        )
        assertEquals(
            "secret_detected",
            validateGitHubProposalForChat(validPush.copy(content = "-----BEGIN RSA PRIVATE KEY-----"), bound)
        )
        assertEquals(
            "secret_detected",
            validateGitHubProposalForChat(validPush.copy(message = "fix ghu_1234567890abcdefghij12345"), bound)
        )
        assertFalse(validChatReplyText("Token ghu_1234567890abcdefghij12345"))
        assertFalse(validChatReplyText("Token ghs_1234567890abcdefghij12345"))
        assertFalse(validChatReplyText("Token ghr_1234567890abcdefghij12345"))
        val validDelete = AgentAction.GitHubWrite("octocat/my-app", "old.html", "Remove old", delete = true)
        assertNull(validateGitHubProposalForChat(validDelete, bound))
    }

    @Test fun agentActionParsesGitHubWritesOnlyInChatOnlyMode() {
        val pushJson = JSONObject().put(
            "githubPush",
            JSONObject()
                .put("repo", "octocat/my-app")
                .put("path", "index.html")
                .put("message", "Add index")
                .put("content", "<h1>Hello</h1>")
        ).toString()
        val parsedPush = parseAgentAction(pushJson, chatOnly = true) as AgentAction.GitHubWrite
        assertEquals("octocat/my-app", parsedPush.repo)
        assertEquals("index.html", parsedPush.path)
        assertFalse(parsedPush.delete)
        assertTrue(runCatching { parseAgentAction(pushJson, chatOnly = false) }.isFailure)

        val delJson = JSONObject().put(
            "githubDelete",
            JSONObject()
                .put("repo", "octocat/my-app")
                .put("path", "old.html")
                .put("message", "Delete old")
        ).toString()
        val parsedDel = parseAgentAction(delJson, chatOnly = true) as AgentAction.GitHubWrite
        assertTrue(parsedDel.delete)
        assertTrue(runCatching { parseAgentAction(delJson, chatOnly = false) }.isFailure)

        val mentionInAnswer = JSONObject().put("answer", "Use \"githubPush\" only after approval.").toString()
        assertEquals(AgentAction.Answer("Use \"githubPush\" only after approval."), parseAgentAction(mentionInAnswer, chatOnly = true))
    }

    @Test fun gitHubClientCreatesReadsPushesAndDeletesFilesSafely() {
        val calls = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            calls.add("${req.method} ${req.url.encodedPath}")
            val (code, body) = when {
                req.method == "POST" && req.url.encodedPath == "/user/repos" ->
                    201 to """{"full_name":"octocat/new-app","default_branch":"main","private":true,"html_url":"https://github.com/octocat/new-app"}"""
                req.method == "GET" && req.url.encodedPath == "/repos/octocat/new-app/contents" ->
                    200 to """[{"path":"README.md","type":"file"},{"path":"src","type":"dir"}]"""
                req.method == "GET" && req.url.encodedPath == "/repos/octocat/new-app/contents/README.md" ->
                    200 to """{"type":"file","sha":"sha_readme","encoding":"base64","content":"${encodeBase64Utf8("# Hello\n")}"}"""
                req.method == "GET" && req.url.encodedPath == "/repos/octocat/new-app/contents/index.html" ->
                    404 to "{}"
                req.method == "PUT" && req.url.encodedPath == "/repos/octocat/new-app/contents/index.html" ->
                    201 to """{"commit":{"sha":"abc1234567890"}}"""
                req.method == "DELETE" && req.url.encodedPath == "/repos/octocat/new-app/contents/README.md" ->
                    200 to """{"commit":{"sha":"def9876543210"}}"""
                else -> 404 to "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val client = GitHubSyncClient(http)
        val created = client.createRepository("ghp_synthetic_tok", "new-app", "Demo", isPrivate = true, autoInit = true)
        assertNotNull(created)
        assertEquals("octocat/new-app", created?.fullName)
        assertTrue(created?.isPrivate == true)

        val files = client.listRepoFiles("ghp_synthetic_tok", "octocat/new-app", "main")
        assertEquals(listOf("README.md", "src/"), files)

        val readme = client.readRepoFile("ghp_synthetic_tok", "octocat/new-app", "main", "README.md")
        assertEquals("# Hello\n", readme?.content)

        val pushOk = client.pushFile("ghp_synthetic_tok", "octocat/new-app", "main", "index.html", "<h1>Hi</h1>", "Add index")
        assertEquals(GitHubWriteResult.Ok("index.html", "abc1234", deleted = false), pushOk)

        val beforeSecret = calls.size
        val secretBlocked = client.pushFile(
            "ghp_synthetic_tok", "octocat/new-app", "main", "leak.txt",
            "sk-1234567890abcdefghij12345", "Oops"
        )
        assertEquals(GitHubWriteResult.Error("secret_detected"), secretBlocked)
        assertEquals(beforeSecret, calls.size)

        val delOk = client.deleteFile("ghp_synthetic_tok", "octocat/new-app", "main", "README.md", "Remove README")
        assertEquals(GitHubWriteResult.Ok("README.md", "def9876", deleted = true), delOk)
    }

    @Test fun contextRunnerAndPromptStrictlyRespectBoundRepo() {
        val hitPaths = AtomicInteger(0)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            hitPaths.incrementAndGet()
            val (code, body) = when (req.url.encodedPath) {
                "/repos/octocat/bound-repo/contents" -> 200 to """[{"path":"app.js","type":"file"}]"""
                "/repos/octocat/bound-repo/contents/app.js" ->
                    200 to """{"type":"file","sha":"s1","encoding":"base64","content":"${encodeBase64Utf8("console.log('ok');")}"}"""
                else -> 404 to "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        McpSessionStore.github = GitHubSessionState(
            username = "octocat",
            token = "ghp_synthetic_tok",
            ownerRepo = "octocat/different-repo",
            snapshot = GitHubSyncSnapshot("1111111 · Other", "success")
        )
        val binding = ChatRepoBinding("octocat/bound-repo", "main")
        val ctx = McpChatContextRunner.collectForChat(
            goal = "Check app.js in this repo",
            connectedPresets = setOf(McpConnectorPreset.GITHUB),
            boundRepo = binding,
            githubClient = GitHubSyncClient(http)
        )
        assertNotNull(ctx)
        assertTrue(hitPaths.get() >= 2)
        val repoCtx = ctx!!.getJSONObject("githubRepo")
        assertEquals("octocat/bound-repo", repoCtx.getString("ownerRepo"))
        assertEquals("console.log('ok');", repoCtx.getJSONObject("file").getString("content"))
        assertFalse(ctx.has("remoteResults"))

        val boundTurn = AgentTurn("Push fix", null, emptyList(), emptyList(), standalone = true, chatOnly = true, boundRepo = binding)
        val boundSys = boundTurn.messages(ModelProvider.OPENAI, responses = false).getJSONObject(0).getString("content")
        assertTrue(boundSys.contains("octocat/bound-repo"))
        assertTrue(boundSys.contains("githubPush"))
        assertTrue(boundSys.contains("githubDelete"))

        val unboundTurn = AgentTurn("Push fix", null, emptyList(), emptyList(), standalone = true, chatOnly = true, boundRepo = null)
        val unboundSys = unboundTurn.messages(ModelProvider.OPENAI, responses = false).getJSONObject(0).getString("content")
        assertTrue(unboundSys.contains("No GitHub repository is connected to this chat"))
    }
}
