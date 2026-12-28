package dev.freedive

import android.content.Context
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal const val MCP_CACHE_TTL_MS = 24L * 60L * 60L * 1000L // 1 day
internal const val MCP_CACHE_MAX_ENTRIES = 64
internal const val MCP_CACHE_MAX_ENTRY_BYTES = 128 * 1024
internal const val MCP_CACHE_MAX_TOTAL_BYTES = 2 * 1024 * 1024 // 2 MB cap keeps phone storage slim

internal data class McpCacheStats(
    val entries: Int,
    val totalBytes: Long,
    val pruned: Int = 0
)

// On-demand, 24-hour auto-expiring cache for public MCP manifests, fetched web text,
// skill hints, and non-sensitive memory notes. Never stores auth tokens or screen text.
internal class McpOnDemandCache(
    private val dir: File,
    private val ttlMs: Long = MCP_CACHE_TTL_MS,
    private val maxEntries: Int = MCP_CACHE_MAX_ENTRIES,
    private val maxEntryBytes: Int = MCP_CACHE_MAX_ENTRY_BYTES,
    private val maxTotalBytes: Long = MCP_CACHE_MAX_TOTAL_BYTES.toLong(),
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()

    fun get(namespace: String, key: String): String? = synchronized(lock) {
        pruneExpiredLocked(clockMs())
        val file = entryFile(namespace, key)
        if (!file.isFile) return null
        val entry = readEnvelope(file) ?: run {
            file.delete()
            return null
        }
        val now = clockMs()
        if (now - entry.createdAtMs >= ttlMs || entry.createdAtMs > now + TimeUnit.MINUTES.toMillis(5)) {
            file.delete()
            return null
        }
        return entry.payload
    }

    fun put(namespace: String, key: String, payload: String): Boolean = synchronized(lock) {
        val rawBytes = payload.toByteArray(Charsets.UTF_8)
        if (rawBytes.size > maxEntryBytes) return false
        if (!ensureDir()) return false
        val now = clockMs()
        pruneExpiredLocked(now)

        val file = entryFile(namespace, key)
        val envelope = JSONObject()
            .put("ns", namespace.take(32))
            .put("ts", now)
            .put("data", payload)
            .toString()
        val envBytes = envelope.toByteArray(Charsets.UTF_8)
        if (envBytes.size > maxEntryBytes + 1024) return false

        val temp = File(dir, "${file.name}.tmp")
        val written = try {
            temp.writeBytes(envBytes)
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: Exception) {
            temp.delete()
            false
        }
        if (!written) {
            temp.delete()
            return false
        }
        enforceBoundsLocked()
        return true
    }

    fun remove(namespace: String, key: String): Boolean = synchronized(lock) {
        val file = entryFile(namespace, key)
        file.exists() && file.delete()
    }

    fun listNamespace(namespace: String, limit: Int = 20): List<String> = synchronized(lock) {
        val now = clockMs()
        pruneExpiredLocked(now)
        val prefix = safeNamespace(namespace) + "_"
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".json") }
            ?: return emptyList()
        val skewLimit = now + TimeUnit.MINUTES.toMillis(5)
        return files
            .mapNotNull { file ->
                val env = readEnvelope(file) ?: return@mapNotNull null
                if (now - env.createdAtMs >= ttlMs || env.createdAtMs > skewLimit) {
                    file.delete()
                    null
                } else {
                    env
                }
            }
            .sortedByDescending { it.createdAtMs }
            .take(limit.coerceIn(1, maxEntries))
            .map { it.payload }
    }

    fun pruneExpired(): McpCacheStats = synchronized(lock) {
        val pruned = pruneExpiredLocked(clockMs())
        val files = cacheFiles()
        McpCacheStats(files.size, files.sumOf { it.length() }, pruned)
    }

    fun stats(): McpCacheStats = synchronized(lock) {
        val pruned = pruneExpiredLocked(clockMs())
        val files = cacheFiles()
        McpCacheStats(files.size, files.sumOf { it.length() }, pruned)
    }

    fun clearAll(): Int = synchronized(lock) {
        val files = dir.listFiles() ?: return 0
        var deleted = 0
        for (file in files) {
            if (file.isFile && file.delete()) deleted++
        }
        deleted
    }

    private fun ensureDir(): Boolean = dir.isDirectory || dir.mkdirs()

    private fun cacheFiles(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.toList().orEmpty()

    private fun pruneExpiredLocked(now: Long): Int {
        if (!dir.isDirectory) return 0
        val files = dir.listFiles() ?: return 0
        var pruned = 0
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(".tmp")) {
                if (now - file.lastModified() > TimeUnit.MINUTES.toMillis(5) && file.delete()) pruned++
                continue
            }
            if (!file.name.endsWith(".json")) continue
            val env = readEnvelope(file)
            val expired = env == null ||
                now - env.createdAtMs >= ttlMs ||
                env.createdAtMs > now + TimeUnit.MINUTES.toMillis(5)
            if (expired && file.delete()) pruned++
        }
        return pruned
    }

    private fun enforceBoundsLocked() {
        val entries = cacheFiles()
            .map { file -> file to (readEnvelope(file)?.createdAtMs ?: file.lastModified()) }
            .sortedBy { it.second }
            .map { it.first }
            .toMutableList()
        var total = entries.sumOf { it.length() }
        while (entries.size > maxEntries || total > maxTotalBytes) {
            val oldest = entries.removeAt(0)
            total -= oldest.length()
            oldest.delete()
        }
    }

    private fun readEnvelope(file: File): CacheEnvelope? {
        return try {
            if (file.length() > maxEntryBytes + 4096) return null
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val ts = obj.optLong("ts", -1L)
            if (ts < 0L || !obj.has("data") || obj.isNull("data")) return null
            CacheEnvelope(ts, obj.optString("data"))
        } catch (_: Exception) {
            null
        }
    }

    private fun entryFile(namespace: String, key: String): File {
        val ns = safeNamespace(namespace)
        val digest = sha256Hex("$ns:$key")
        return File(dir, "${ns}_${digest}.json")
    }

    private fun safeNamespace(namespace: String): String =
        namespace.lowercase().replace(Regex("""[^a-z0-9_-]"""), "_").take(24).ifEmpty { "mcp" }

    private fun sha256Hex(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return bytes.take(16).joinToString("") { "%02x".format(it) }
    }

    private data class CacheEnvelope(val createdAtMs: Long, val payload: String)

    companion object {
        @Volatile private var shared: McpOnDemandCache? = null

        fun get(context: Context): McpOnDemandCache {
            shared?.let { return it }
            return synchronized(this) {
                shared ?: McpOnDemandCache(File(context.applicationContext.cacheDir, "mcp_cache"))
                    .also {
                        it.pruneExpired()
                        shared = it
                    }
            }
        }
    }
}
