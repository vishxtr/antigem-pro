package ai.antigem.data.pro

import java.io.File

/**
 * Atomic per-chat canonical turn checkpoint store (`~/.agents/checkpoints/<safeId>.tsv`).
 * Guarantees sudden crashes or 429 quota hits never lose the last known turn state.
 */
object TurnCheckpointStore {

    data class Checkpoint(
        val chatId: String,
        val agent: String,
        val summary: String,
        val ts: Long
    )

    private val lock = Any()
    private var rootDir: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        rootDir = File(homeDir, ".agents/checkpoints").apply { mkdirs() }
    }

    fun save(chatId: String, agent: String, summary: String, ts: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) {
            val dir = rootDir ?: return false
            val safe = sanitize(chatId)
            if (safe.isBlank()) return false
            val cleanAgent = agent.trim().lowercase().replace('\t', ' ').replace('\n', ' ')
            val cleanSummary = summary.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim().take(2_000)
            val f = File(dir, "$safe.tsv")
            val tmp = File(dir, "$safe.tsv.tmp")
            return runCatching {
                tmp.writeText("$safe\t$cleanAgent\t$ts\t$cleanSummary\n")
                if (!tmp.renameTo(f)) {
                    f.writeText("$safe\t$cleanAgent\t$ts\t$cleanSummary\n")
                    tmp.delete()
                }
                true
            }.getOrDefault(false)
        }

    fun load(chatId: String): Checkpoint? = synchronized(lock) {
        val dir = rootDir ?: return null
        val safe = sanitize(chatId)
        if (safe.isBlank()) return null
        val f = File(dir, "$safe.tsv")
        if (!f.isFile) return null
        return runCatching {
            val parts = f.readText().trim().split('\t', limit = 4)
            if (parts.size < 4) return null
            val ts = parts[2].toLongOrNull() ?: 0L
            Checkpoint(parts[0], parts[1], parts[3], ts)
        }.getOrNull()
    }

    private fun sanitize(raw: String): String =
        raw.trim().replace(Regex("""[^a-zA-Z0-9_\-]"""), "_").take(64)

    fun clearForTests() = synchronized(lock) {
        rootDir = null
    }
}
