package ai.antigem.data.pro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

/**
 * Approval-gated Self-Improvement queue (`~/.agents/improve/queue.tsv`).
 * - **L0** (low risk): informational tuning/note suggestions.
 * - **L1** (approval-gated): proposes adding a rule into [SharedMemoryStore] once approved.
 */
object SelfImproveQueue {

    enum class Level { L0, L1 }
    enum class Status { PENDING, APPROVED, REJECTED }

    data class Suggestion(
        val id: String,
        val level: Level,
        val title: String,
        val detail: String,
        val status: Status = Status.PENDING,
        val ts: Long = System.currentTimeMillis()
    )

    private val lock = Any()
    private val items = ArrayList<Suggestion>()
    private var file: File? = null

    private val _suggestions = MutableStateFlow<List<Suggestion>>(emptyList())
    val suggestions: StateFlow<List<Suggestion>> = _suggestions.asStateFlow()

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/improve").apply { mkdirs() }
        file = File(dir, "queue.tsv")
        loadLocked()
    }

    fun propose(level: Level, title: String, detail: String): Suggestion = synchronized(lock) {
        val s = Suggestion(
            id = "imp_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            level = level,
            title = clean(title, 80),
            detail = clean(detail, 300),
            status = Status.PENDING,
            ts = System.currentTimeMillis()
        )
        items.add(0, s)
        persistLocked()
        s
    }

    fun approve(id: String): Boolean {
        val approved = synchronized(lock) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val next = items[idx].copy(status = Status.APPROVED)
            items[idx] = next
            persistLocked()
            next
        }
        if (approved.level == Level.L1) {
            val existing = SharedMemoryStore.getRules().trim()
            val ruleLine = "- ${approved.title}: ${approved.detail}"
            if (!existing.contains(approved.title)) {
                SharedMemoryStore.setRules(if (existing.isEmpty()) ruleLine else "$existing\n$ruleLine")
            }
        } else {
            SharedMemoryStore.put("improve_${approved.id}", "${approved.title}: ${approved.detail}", scope = "self_improve", sourceAgent = "improve")
        }
        return true
    }

    fun reject(id: String): Boolean = synchronized(lock) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return false
        items[idx] = items[idx].copy(status = Status.REJECTED)
        persistLocked()
        true
    }

    fun pendingCount(): Int = synchronized(lock) { items.count { it.status == Status.PENDING } }

    private fun clean(s: String, max: Int): String =
        s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(max)

    private fun loadLocked() {
        items.clear()
        val f = file ?: return
        if (f.isFile) {
            runCatching {
                f.readLines().forEach { line ->
                    if (line.isBlank()) return@forEach
                    val p = line.split('\t')
                    if (p.size < 6) return@forEach
                    items.add(
                        Suggestion(
                            id = p[0],
                            level = runCatching { Level.valueOf(p[1]) }.getOrDefault(Level.L0),
                            title = p[2],
                            detail = p[3],
                            status = runCatching { Status.valueOf(p[4]) }.getOrDefault(Status.PENDING),
                            ts = p[5].toLongOrNull() ?: 0L
                        )
                    )
                }
            }
        }
        _suggestions.value = items.toList()
    }

    private fun persistLocked() {
        _suggestions.value = items.toList()
        val f = file ?: return
        runCatching {
            val text = buildString {
                for (s in items) {
                    append(s.id).append('\t')
                        .append(s.level.name).append('\t')
                        .append(clean(s.title, 80)).append('\t')
                        .append(clean(s.detail, 300)).append('\t')
                        .append(s.status.name).append('\t')
                        .append(s.ts).append('\n')
                }
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
        }
    }

    fun clearForTests() = synchronized(lock) {
        items.clear()
        file = null
        _suggestions.value = emptyList()
    }
}
