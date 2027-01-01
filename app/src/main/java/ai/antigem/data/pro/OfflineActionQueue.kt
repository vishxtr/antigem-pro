package ai.antigem.data.pro

import java.io.File
import java.util.UUID

/**
 * Persistent FIFO offline action queue (`~/.agents/queue/offline-actions.tsv`).
 * Stores actions that fail due to spotty connectivity or app termination so
 * [CheckpointBackgroundWorker] can replay them safely without losing work.
 */
object OfflineActionQueue {

    data class QueuedAction(
        val id: String,
        val kind: String,
        val payload: String,
        val attempts: Int = 0,
        val maxAttempts: Int = 3,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private const val MAX_ITEMS = 100
    private val lock = Any()
    private val items = ArrayDeque<QueuedAction>()
    private var file: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/queue").apply { mkdirs() }
        file = File(dir, "offline-actions.tsv")
        loadLocked()
    }

    fun enqueue(kind: String, payload: String, maxAttempts: Int = 3): QueuedAction = synchronized(lock) {
        val action = QueuedAction(
            id = "q_" + UUID.randomUUID().toString().replace("-", "").take(10),
            kind = clean(kind, 40),
            payload = clean(payload, 500),
            attempts = 0,
            maxAttempts = maxAttempts.coerceIn(1, 10)
        )
        items.addLast(action)
        while (items.size > MAX_ITEMS) items.removeFirst()
        persistLocked()
        action
    }

    fun pending(): List<QueuedAction> = synchronized(lock) { items.toList() }

    /**
     * Drains up to [limit] queued items through [executor].
     * Successful items are removed; failed items increment `attempts` and drop after `maxAttempts`.
     */
    fun processBatch(limit: Int = 10, executor: (QueuedAction) -> Boolean): Pair<Int, Int> {
        val snapshot = synchronized(lock) { items.take(limit.coerceIn(1, MAX_ITEMS)) }
        var okCount = 0
        var failCount = 0
        val toRemove = HashSet<String>()
        val updated = HashMap<String, QueuedAction>()

        for (item in snapshot) {
            val ok = runCatching { executor(item) }.getOrDefault(false)
            if (ok) {
                okCount++
                toRemove.add(item.id)
            } else {
                failCount++
                val nextAttempts = item.attempts + 1
                if (nextAttempts >= item.maxAttempts) {
                    toRemove.add(item.id)
                } else {
                    updated[item.id] = item.copy(attempts = nextAttempts)
                }
            }
        }

        synchronized(lock) {
            val rebuilt = ArrayDeque<QueuedAction>()
            for (cur in items) {
                when {
                    cur.id in toRemove -> {}
                    cur.id in updated -> rebuilt.addLast(updated.getValue(cur.id))
                    else -> rebuilt.addLast(cur)
                }
            }
            items.clear()
            items.addAll(rebuilt)
            persistLocked()
        }
        return okCount to failCount
    }

    fun clearForTests() = synchronized(lock) {
        items.clear()
        file = null
    }

    private fun clean(s: String, max: Int): String =
        s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(max)

    private fun persistLocked() {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val text = items.joinToString("\n") {
                "${it.id}\t${it.kind}\t${it.payload}\t${it.attempts}\t${it.maxAttempts}\t${it.createdAtMs}"
            }
            f.writeText(if (text.isEmpty()) "" else "$text\n")
        } catch (_: Throwable) {
            // Best-effort local persistence
        }
    }

    private fun loadLocked() {
        items.clear()
        val f = file ?: return
        if (!f.isFile) return
        try {
            f.readLines().forEach { line ->
                val p = line.split('\t', limit = 6)
                if (p.size == 6) {
                    items.addLast(
                        QueuedAction(
                            id = p[0],
                            kind = p[1],
                            payload = p[2],
                            attempts = p[3].toIntOrNull() ?: 0,
                            maxAttempts = p[4].toIntOrNull() ?: 3,
                            createdAtMs = p[5].toLongOrNull() ?: 0L
                        )
                    )
                }
            }
        } catch (_: Throwable) {
            // Best-effort local restore
        }
    }
}
