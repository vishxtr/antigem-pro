package ai.antigem.data.pro

import ai.antigem.data.ipc.ProEventBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Universal Cross-Agent Swarm Orchestrator & Shared Message Board.
 * Brings `agy`-style `/swarm` coordination (coordinator + named parallel workers + `@verifier`
 * on one live message board) to ALL 5 coding agents (`opencode`, `agy`, `claude`, `codex`, `dsh`)
 * with zero LLM tokens spent on polling or bookkeeping.
 *
 * - Thread-safe, lock-free UI reads via [state] StateFlow.
 * - Hard safety cap (`MAX_WORKERS = 6`) to prevent runaway quota drain.
 * - Compact schema-once TOON export ([toToonSummary]) for 30–60% fewer handoff tokens.
 * - Automatic worktree/branch metadata & atomic persistence under `~/.agents/swarm/board.txt`.
 */
object SwarmBoard {

    const val MAX_WORKERS = 6
    private const val MAX_MESSAGES = 80

    enum class WorkerStatus { WAITING, WORKING, DONE, FAILED, CANCELLED }

    data class Worker(
        val id: String,
        val agent: String,
        val role: String,
        val status: WorkerStatus,
        val task: String,
        val branch: String = "",
        val worktreePath: String = "",
        val result: String = "",
        val updatedAt: Long = System.currentTimeMillis()
    )

    data class BoardMessage(
        val seq: Long,
        val ts: Long,
        val from: String,
        val to: String,
        val body: String
    )

    data class SwarmSnapshot(
        val active: Boolean = false,
        val title: String = "",
        val budgetNote: String = "cap: $MAX_WORKERS workers",
        val workers: List<Worker> = emptyList(),
        val messages: List<BoardMessage> = emptyList(),
        val updatedAt: Long = 0L
    )

    private val lock = Any()
    private val msgSeq = AtomicLong(0L)
    private var boardFile: File? = null
    private var currentTitle: String = ""
    private var active: Boolean = false
    private val workers = LinkedHashMap<String, Worker>()
    private val messages = ArrayDeque<BoardMessage>(MAX_MESSAGES)

    private val _state = MutableStateFlow(SwarmSnapshot())
    val state: StateFlow<SwarmSnapshot> = _state.asStateFlow()

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/swarm").apply { mkdirs() }
        boardFile = File(dir, "board.tsv")
        loadLocked()
        publishStateLocked()
    }

    /** Starts a fresh swarm session and posts the coordinator brief on the board. */
    fun startSwarm(title: String, coordinator: String = "coordinator", brief: String = ""): SwarmSnapshot =
        synchronized(lock) {
            currentTitle = title.trim().ifBlank { "Swarm Task" }.take(120)
            active = true
            workers.clear()
            messages.clear()
            msgSeq.set(0L)
            if (brief.isNotBlank()) {
                appendMessageLocked(coordinator, "all", brief)
            }
            val snap = publishStateLocked()
            persistLocked()
            ProEventBus.publish("swarm.started", "$currentTitle|by=$coordinator", coordinator)
            snap
        }

    /**
     * Registers or updates a worker on the board. Returns false if adding a new worker
     * would exceed [MAX_WORKERS].
     */
    fun upsertWorker(
        id: String,
        agent: String,
        role: String,
        task: String,
        status: WorkerStatus = WorkerStatus.WORKING,
        branch: String = "",
        worktreePath: String = "",
        result: String = ""
    ): Boolean = synchronized(lock) {
        val cleanId = sanitizeId(id)
        if (cleanId.isBlank()) return false
        if (!workers.containsKey(cleanId) && workers.size >= MAX_WORKERS) return false
        val w = Worker(
            id = cleanId,
            agent = agent.trim().lowercase().ifBlank { "opencode" },
            role = role.trim().ifBlank { "worker" }.take(40),
            status = status,
            task = task.trim().take(240),
            branch = branch.trim().take(80),
            worktreePath = worktreePath.trim().take(200),
            result = result.trim().take(240),
            updatedAt = System.currentTimeMillis()
        )
        workers[cleanId] = w
        if (!active) active = true
        publishStateLocked()
        persistLocked()
        ProEventBus.publishCoalesced(
            "swarm.worker",
            "${w.id}|${w.agent}|${w.status.name}|${w.branch}",
            w.id,
            minIntervalMs = 80L
        )
        true
    }

    fun updateWorkerStatus(id: String, status: WorkerStatus, result: String = ""): Boolean =
        synchronized(lock) {
            val cleanId = sanitizeId(id)
            val prev = workers[cleanId] ?: return false
            val next = prev.copy(
                status = status,
                result = result.ifBlank { prev.result }.take(240),
                updatedAt = System.currentTimeMillis()
            )
            workers[cleanId] = next
            publishStateLocked()
            persistLocked()
            ProEventBus.publish("swarm.worker", "${next.id}|${next.agent}|${next.status.name}|${next.result.take(80)}", next.id)
            true
        }

    /** Posts a board message with automatic `@mention` extraction when [to] is blank. */
    fun postMessage(from: String, body: String, to: String = ""): BoardMessage = synchronized(lock) {
        val resolvedTo = to.trim().ifBlank { extractMention(body) }.ifBlank { "all" }
        val msg = appendMessageLocked(from, resolvedTo, body)
        publishStateLocked()
        persistLocked()
        ProEventBus.publish("swarm.msg", "#${msg.seq} ${msg.from}->${msg.to}: ${msg.body.take(120)}", msg.from)
        msg
    }

    /** Marks all active workers CANCELLED and posts a stop notice on the board. */
    fun cancelAll(reason: String = "stopped_by_user"): Int = synchronized(lock) {
        var count = 0
        for ((k, w) in workers) {
            if (w.status == WorkerStatus.WORKING || w.status == WorkerStatus.WAITING) {
                workers[k] = w.copy(
                    status = WorkerStatus.CANCELLED,
                    result = reason.take(120),
                    updatedAt = System.currentTimeMillis()
                )
                count++
            }
        }
        active = false
        appendMessageLocked("system", "all", "CANCELLED ($count active workers): $reason")
        publishStateLocked()
        persistLocked()
        ProEventBus.publish("swarm.cancelled", "count=$count|$reason", "system")
        count
    }

    fun clear() = synchronized(lock) {
        active = false
        currentTitle = ""
        workers.clear()
        messages.clear()
        msgSeq.set(0L)
        publishStateLocked()
        persistLocked()
    }

    /**
     * Compact schema-once TOON representation of the board for passing context to any LLM
     * (`opencode`, `agy`, `claude`, `codex`, `dsh`) with 30–60% fewer tokens than JSON.
     */
    fun toToonSummary(maxMessages: Int = 12): String = synchronized(lock) {
        val workerRows = workers.values.map { w ->
            listOf(w.id, w.agent, w.role, w.status.name, w.branch.ifBlank { "-" }, w.task.take(60))
        }
        val msgRows = messages.takeLast(maxMessages.coerceIn(1, MAX_MESSAGES)).map { m ->
            listOf("#${m.seq}", m.from, m.to, m.body.take(120))
        }
        buildString {
            append("swarm: ").append(currentTitle.ifBlank { "(idle)" })
                .append(" [").append(if (active) "ACTIVE" else "IDLE").appendLine("]")
            appendLine(
                ToonCodec.encodeTable(
                    "workers",
                    listOf("id", "agent", "role", "status", "branch", "task"),
                    workerRows
                )
            )
            if (msgRows.isNotEmpty()) {
                appendLine(
                    ToonCodec.encodeTable(
                        "msgs",
                        listOf("seq", "from", "to", "body"),
                        msgRows
                    )
                )
            }
        }.trimEnd()
    }

    private fun appendMessageLocked(from: String, to: String, body: String): BoardMessage {
        val cleanFrom = sanitizeId(from).ifBlank { "agent" }
        val cleanTo = sanitizeId(to).ifBlank { "all" }
        val cleanBody = body.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim().take(500)
        val msg = BoardMessage(
            seq = msgSeq.incrementAndGet(),
            ts = System.currentTimeMillis(),
            from = cleanFrom,
            to = cleanTo,
            body = cleanBody
        )
        if (messages.size >= MAX_MESSAGES) messages.removeFirst()
        messages.addLast(msg)
        return msg
    }

    private fun extractMention(body: String): String {
        val m = Regex("""@([a-zA-Z0-9_\-]+)""").find(body) ?: return ""
        return sanitizeId(m.groupValues[1])
    }

    private fun sanitizeId(raw: String): String =
        raw.trim().lowercase().replace(Regex("""[^a-z0-9_\-]"""), "").take(24)

    private fun publishStateLocked(): SwarmSnapshot {
        val snap = SwarmSnapshot(
            active = active,
            title = currentTitle,
            workers = workers.values.toList(),
            messages = messages.toList(),
            updatedAt = System.currentTimeMillis()
        )
        _state.value = snap
        return snap
    }

    private fun persistLocked() {
        val f = boardFile ?: return
        runCatching {
            val content = buildString {
                append("M\t").append(if (active) "1" else "0").append('\t')
                    .append(currentTitle.replace('\t', ' ')).append('\n')
                for (w in workers.values) {
                    append("W\t").append(w.id).append('\t').append(w.agent).append('\t')
                        .append(w.role).append('\t').append(w.status.name).append('\t')
                        .append(w.task.replace('\t', ' ')).append('\t')
                        .append(w.branch).append('\t')
                        .append(w.worktreePath).append('\t')
                        .append(w.result.replace('\t', ' ')).append('\n')
                }
                for (m in messages) {
                    append("B\t").append(m.seq).append('\t').append(m.ts).append('\t')
                        .append(m.from).append('\t').append(m.to).append('\t')
                        .append(m.body).append('\n')
                }
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(f)) {
                f.writeText(content)
                tmp.delete()
            }
        }
    }

    private fun loadLocked() {
        val f = boardFile ?: return
        if (!f.isFile) return
        runCatching {
            workers.clear()
            messages.clear()
            var maxSeq = 0L
            for (line in f.readLines()) {
                val p = line.split('\t')
                when (p.firstOrNull()) {
                    "M" -> if (p.size >= 3) {
                        active = p[1] == "1"
                        currentTitle = p[2]
                    }
                    "W" -> if (p.size >= 9) {
                        val st = runCatching { WorkerStatus.valueOf(p[4]) }.getOrDefault(WorkerStatus.WAITING)
                        workers[p[1]] = Worker(p[1], p[2], p[3], st, p[5], p[6], p[7], p[8])
                    }
                    "B" -> if (p.size >= 6) {
                        val seq = p[1].toLongOrNull() ?: continue
                        val ts = p[2].toLongOrNull() ?: 0L
                        messages.addLast(BoardMessage(seq, ts, p[3], p[4], p[5]))
                        if (seq > maxSeq) maxSeq = seq
                    }
                }
            }
            msgSeq.set(maxSeq)
        }
    }

    fun clearForTests() = synchronized(lock) {
        boardFile = null
        active = false
        currentTitle = ""
        workers.clear()
        messages.clear()
        msgSeq.set(0L)
        _state.value = SwarmSnapshot()
    }
}
