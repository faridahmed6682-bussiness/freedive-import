package dev.freedive

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Base64
import org.json.JSONObject

internal const val MAX_GITHUB_FILE_PATH_CHARS = 200
internal const val MAX_GITHUB_PUSH_BYTES = 128 * 1024
internal const val MAX_GITHUB_READ_CHARS = 2_400
internal const val MAX_GITHUB_REPO_NAME_CHARS = 100
internal const val MAX_GITHUB_REPO_DESC_CHARS = 200

private val newRepoNameRegex = Regex("""^[A-Za-z0-9._-]{1,100}$""")
private val githubPathSegmentRegex = Regex("""^[A-Za-z0-9._@+-]{1,100}$""")
private val githubSecretLeakRegex = Regex(
    """(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9_-]{16,}|""" +
        """AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|Bearer\s+[A-Za-z0-9._\-]{20,}|""" +
        """AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----)"""
)

internal fun isValidNewRepoName(name: String): Boolean {
    val clean = name.trim()
    return newRepoNameRegex.matches(clean) && clean !in setOf(".", "..") &&
        !clean.endsWith(".git", ignoreCase = true) && !clean.startsWith('.')
}

internal fun isValidGitHubFilePath(rawPath: String): Boolean {
    val path = rawPath.trim()
    if (path.length !in 1..MAX_GITHUB_FILE_PATH_CHARS) return false
    if (path.startsWith('/') || path.endsWith('/') || path.contains('\\') || path.contains("//")) return false
    if (path.contains('\u0000') || path.contains('?') || path.contains('#') || path.contains('%')) return false
    if (path.codePoints().anyMatch {
            Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() ||
                Character.getType(it) == Character.SURROGATE.toInt()
        }
    ) return false
    val segments = path.split('/')
    return segments.all { seg ->
        seg.isNotEmpty() && seg !in setOf(".", "..") &&
            !seg.equals(".git", ignoreCase = true) &&
            githubPathSegmentRegex.matches(seg)
    }
}

internal fun containsGitHubSecretLeak(content: String): Boolean =
    githubSecretLeakRegex.containsMatchIn(content)

internal fun encodeBase64Utf8(text: String): String =
    Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

internal fun decodeBase64Utf8(encoded: String): String? = try {
    val clean = encoded.replace("\n", "").replace("\r", "").trim()
    val bytes = Base64.getDecoder().decode(clean)
    if (bytes.size > MAX_GITHUB_PUSH_BYTES) null else bytes.decodeToString(throwOnInvalidSequence = true)
} catch (_: Exception) {
    null
}

// Non-secret per-chat repository binding. Tokens NEVER live here.
internal data class ChatRepoBinding(
    val ownerRepo: String,
    val branch: String = "main"
) {
    val isValid: Boolean get() = isValidGitHubRepo(ownerRepo) && isValidGitHubBranch(branch)

    fun allowsRepo(candidateRepo: String): Boolean =
        isValid && isValidGitHubRepo(candidateRepo) && ownerRepo.equals(candidateRepo.trim(), ignoreCase = true)

    fun toJson(): JSONObject = JSONObject()
        .put("ownerRepo", ownerRepo.trim())
        .put("branch", branch.trim())

    companion object {
        fun fromJson(raw: String): ChatRepoBinding? = try {
            val obj = JSONObject(raw)
            val repo = obj.optString("ownerRepo").trim()
            val branch = obj.optString("branch", "main").trim().ifEmpty { "main" }
            ChatRepoBinding(repo, branch).takeIf { it.isValid }
        } catch (_: Exception) {
            null
        }
    }
}

// Persists non-secret per-chat repository bindings; private chats remain strictly in memory.
internal object ChatRepoBindings {
    private const val PREFS_NAME = "freedive.chat_repos"
    private var prefs: SharedPreferences? = null
    private val bindings = LinkedHashMap<String, ChatRepoBinding>()
    private val ephemeral = LinkedHashMap<String, ChatRepoBinding>()

    @Synchronized
    fun connect(context: Context) {
        if (prefs != null) return
        val store = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = store
        for ((chatId, raw) in store.all) {
            if (raw !is String) continue
            ChatRepoBinding.fromJson(raw)?.let { bindings[chatId] = it }
        }
    }

    @Synchronized
    fun get(chatId: String, privateChat: Boolean): ChatRepoBinding? =
        if (privateChat) ephemeral[chatId] else bindings[chatId]

    @Synchronized
    fun set(chatId: String, binding: ChatRepoBinding, privateChat: Boolean): Boolean {
        if (chatId.isBlank() || !binding.isValid) return false
        val clean = ChatRepoBinding(binding.ownerRepo.trim(), binding.branch.trim())
        if (privateChat) {
            ephemeral[chatId] = clean
        } else {
            bindings[chatId] = clean
            prefs?.edit { putString(chatId, clean.toJson().toString()) }
        }
        return true
    }

    @Synchronized
    fun clear(chatId: String, privateChat: Boolean = false) {
        if (privateChat) {
            ephemeral.remove(chatId)
        } else {
            bindings.remove(chatId)
            ephemeral.remove(chatId)
            prefs?.edit { remove(chatId) }
        }
    }

    @Synchronized
    fun clearEphemeral(chatId: String) {
        ephemeral.remove(chatId)
    }

    @Synchronized
    fun allPersistent(): Map<String, ChatRepoBinding> = LinkedHashMap(bindings)

    @Synchronized
    fun resetForTest() {
        bindings.clear()
        ephemeral.clear()
        prefs = null
    }
}

internal data class GitHubRepoCreated(
    val fullName: String,
    val defaultBranch: String,
    val isPrivate: Boolean,
    val htmlUrl: String
)

internal data class GitHubFileContent(
    val path: String,
    val sha: String,
    val content: String
)

internal sealed class GitHubWriteResult {
    data class Ok(val path: String, val commitSha: String, val deleted: Boolean) : GitHubWriteResult()
    data class Error(val reason: String) : GitHubWriteResult()
}

internal fun extractRepoPathCandidate(goal: String): String? {
    val pathRegex = Regex("""(?<![\w/])([A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*\.[A-Za-z0-9]{1,10})(?![\w/])""")
    for (match in pathRegex.findAll(goal)) {
        val candidate = match.groupValues[1]
        if (isValidGitHubFilePath(candidate) && !candidate.endsWith(".com", true) && !candidate.endsWith(".org", true)) {
            return candidate
        }
    }
    return null
}

internal fun isGitHubRepoQuestion(goal: String): Boolean {
    val lower = goal.lowercase()
    return lower.contains("github") || lower.contains("repo") || lower.contains("repository") ||
        lower.contains("commit") || lower.contains("branch") || lower.contains("push") ||
        lower.contains("delete") || lower.contains("file") || lower.contains("workflow") ||
        lower.contains("রিপো") || lower.contains("ফাইল") || lower.contains("পুশ") ||
        lower.contains("ডিলিট") || lower.contains("কমিট") || lower.contains("কোড") ||
        extractRepoPathCandidate(goal) != null
}

internal fun validateGitHubProposalForChat(
    proposal: AgentAction.GitHubWrite,
    binding: ChatRepoBinding?
): String? {
    if (binding == null || !binding.isValid) return "no_repo_bound"
    if (!binding.allowsRepo(proposal.repo)) return "repo_out_of_scope"
    if (!isValidGitHubFilePath(proposal.path)) return "invalid_path"
    // Workflow files are code execution; only the reviewed built-in
    // templates in MCP Hub may create them, never a model proposal.
    if (isGitHubChatRefusedPath(proposal.path)) return "workflow_via_hub"
    if (proposal.message.isBlank() || proposal.message.length > 160 || !proposal.message.replace('\n', ' ').isVisibleValue(160)) {
        return "invalid_commit_message"
    }
    if (containsGitHubSecretLeak(proposal.message)) return "secret_detected"
    if (!proposal.delete) {
        val body = proposal.content ?: return "missing_content"
        if (body.toByteArray(Charsets.UTF_8).size > MAX_GITHUB_PUSH_BYTES) return "content_too_large"
        if (containsGitHubSecretLeak(body)) return "secret_detected"
    }
    return null
}
