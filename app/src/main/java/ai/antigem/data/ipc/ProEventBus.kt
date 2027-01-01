package ai.antigem.data.ipc

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * High-speed, zero-jitter in-process pub/sub event bus for AntiGem Pro.
 * - Sub-millisecond coroutine wakeup via [events] SharedFlow.
 * - Lock-free latest snapshot via [snapshot] StateFlow for Compose UI reads (no main-thread contention).
 * - Batched daemon disk writer (`drainTo`) collapses bursty writes into single UFS I/O calls.
 * - Priority-aware persistence: critical events (`quota.hit`, `task.done`, `kill`, `handoff`,
 *   `approval.*`) are written even under heavy queue load; high-frequency churn stays in RAM only.
 * - Coalesced publisher ([publishCoalesced]) prevents UI jitter from rapid producer loops.
 */
object ProEventBus {

    data class Event(
        val seq: Long,
        val ts: Long,
        val topic: String,
        val source: String,
        val payload: String
    )

    private const val MAX_HISTORY = 128
    private const val MAX_QUEUE = 512
    private const val MAX_DRAIN_BATCH = 64
    private val seqGen = AtomicLong(0L)
    private val droppedLowPriority = AtomicLong(0L)
    private val lastCoalescedTs = ConcurrentHashMap<String, Long>()
    private val lock = Any()
    private val history = ArrayDeque<Event>(MAX_HISTORY)
    private var logFile: File? = null

    private val writeQueue = LinkedBlockingQueue<String>(MAX_QUEUE)
    private val criticalQueue = LinkedBlockingQueue<String>(128)
    @Volatile private var writerStarted = false

    private val _events = MutableSharedFlow<Event>(
        replay = 0,
        extraBufferCapacity = 128
    )
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private val _snapshot = MutableStateFlow<List<Event>>(emptyList())
    /** Lock-free latest event window suitable for direct Compose observation. */
    val snapshot: StateFlow<List<Event>> = _snapshot.asStateFlow()

    private fun isHighPriority(topic: String): Boolean {
        val t = topic.lowercase()
        return t == "quota.hit" ||
            t == "task.done" ||
            t == "task.failed" ||
            t == "kill" ||
            t.startsWith("kill.") ||
            t.startsWith("handoff") ||
            t.startsWith("approval.")
    }

    private fun shouldSkipDisk(topic: String): Boolean {
        val t = topic.lowercase()
        return t == "screen.content" || t == "stream.delta" || t == "ui.tick"
    }

    private fun startWriterIfNeeded() {
        if (writerStarted) return
        writerStarted = true
        Thread({
            var writesSinceTrim = 0
            val batch = ArrayList<String>(MAX_DRAIN_BATCH)
            while (true) {
                try {
                    batch.clear()
                    // Drain critical events first so quota/kill/task events are never starved
                    criticalQueue.drainTo(batch, MAX_DRAIN_BATCH)
                    if (batch.isEmpty()) {
                        val first = writeQueue.take()
                        batch.add(first)
                        criticalQueue.drainTo(batch, MAX_DRAIN_BATCH - 1)
                        writeQueue.drainTo(batch, MAX_DRAIN_BATCH - batch.size)
                    }
                    val f = synchronized(lock) { logFile } ?: continue
                    val combined = buildString(batch.size * 96) {
                        for (line in batch) append(line)
                    }
                    f.appendText(combined)
                    writesSinceTrim += batch.size
                    if (writesSinceTrim >= 64 && f.length() > 64_000L) {
                        writesSinceTrim = 0
                        val trimmed = synchronized(lock) {
                            history.joinToString("\n") { "${it.seq}\t${it.ts}\t${it.topic}\t${it.source}\t${it.payload}" } + "\n"
                        }
                        val tmp = File(f.parentFile, "${f.name}.tmp")
                        tmp.writeText(trimmed)
                        if (!tmp.renameTo(f)) {
                            f.writeText(trimmed)
                            tmp.delete()
                        }
                    }
                } catch (_: Throwable) {
                    // Never crash the background IPC daemon thread
                }
            }
        }, "antipro-ipc-log").apply {
            isDaemon = true
            start()
        }
    }

    fun init(homeDir: File) {
        synchronized(lock) {
            val dir = File(homeDir, ".agents/ipc").apply { mkdirs() }
            logFile = File(dir, "events.jsonl")
            history.clear()
            val f = logFile
            if (f != null && f.isFile) {
                runCatching {
                    val lines = f.readLines().takeLast(MAX_HISTORY)
                    var maxSeq = 0L
                    for (line in lines) {
                        val parts = line.split('\t', limit = 5)
                        if (parts.size < 5) continue
                        val seq = parts[0].toLongOrNull() ?: continue
                        val ts = parts[1].toLongOrNull() ?: 0L
                        history.addLast(Event(seq, ts, parts[2], parts[3], parts[4]))
                        if (seq > maxSeq) maxSeq = seq
                    }
                    seqGen.set(maxSeq)
                }
            }
            _snapshot.value = history.toList()
            startWriterIfNeeded()
        }
    }

    fun publish(topic: String, payload: String = "", source: String = "app"): Event {
        val cleanTopic = topic.trim().ifBlank { "general" }.take(80)
        val cleanSource = source.trim().ifBlank { "app" }.take(40)
        val cleanPayload = payload.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').take(1_000)
        val ev = Event(
            seq = seqGen.incrementAndGet(),
            ts = System.currentTimeMillis(),
            topic = cleanTopic,
            source = cleanSource,
            payload = cleanPayload
        )
        val snap = synchronized(lock) {
            if (history.size >= MAX_HISTORY) history.removeFirst()
            history.addLast(ev)
            history.toList()
        }
        _snapshot.value = snap

        if (!shouldSkipDisk(cleanTopic) && logFile != null) {
            val line = "${ev.seq}\t${ev.ts}\t${ev.topic}\t${ev.source}\t${ev.payload}\n"
            if (isHighPriority(cleanTopic)) {
                if (!criticalQueue.offer(line)) {
                    writeQueue.offer(line)
                }
            } else if (!writeQueue.offer(line)) {
                droppedLowPriority.incrementAndGet()
            }
        }
        _events.tryEmit(ev)
        return ev
    }

    /**
     * Publishes at most once per [minIntervalMs] for a given [topic] to prevent UI jitter
     * from high-frequency producers (scroll/progress/accessibility bursts).
     * Returns null when throttled.
     */
    fun publishCoalesced(
        topic: String,
        payload: String = "",
        source: String = "app",
        minIntervalMs: Long = 100L
    ): Event? {
        val cleanTopic = topic.trim().ifBlank { "general" }.take(80)
        val now = System.currentTimeMillis()
        val prev = lastCoalescedTs[cleanTopic] ?: 0L
        if (now - prev < minIntervalMs.coerceAtLeast(16L)) return null
        lastCoalescedTs[cleanTopic] = now
        return publish(cleanTopic, payload, source)
    }

    fun recent(limit: Int = 20, topicPrefix: String = "", sinceSeq: Long = 0L): List<Event> {
        val current = _snapshot.value
        val p = topicPrefix.trim().lowercase()
        val filtered = current.filter { ev ->
            (sinceSeq <= 0L || ev.seq > sinceSeq) &&
                (p.isEmpty() || ev.topic.lowercase().startsWith(p))
        }
        return filtered.takeLast(limit.coerceIn(1, MAX_HISTORY))
    }

    fun totalPublished(): Long = seqGen.get()
    fun droppedCount(): Long = droppedLowPriority.get()

    /**
     * Suspends with zero polling until an event matching [topicPrefix] and [containsText] arrives,
     * or returns null when [timeoutMs] elapses.
     */
    suspend fun awaitEvent(
        topicPrefix: String = "",
        containsText: String = "",
        timeoutMs: Long = 15_000L
    ): Event? {
        val prefix = topicPrefix.trim().lowercase()
        val needle = containsText.trim().lowercase()
        return withTimeoutOrNull(timeoutMs.coerceIn(50L, 60_000L)) {
            _events.first { ev ->
                val topicOk = prefix.isEmpty() || ev.topic.lowercase().startsWith(prefix)
                val textOk = needle.isEmpty() ||
                    ev.payload.lowercase().contains(needle) ||
                    ev.topic.lowercase().contains(needle) ||
                    ev.source.lowercase().contains(needle)
                topicOk && textOk
            }
        }
    }

    fun formatCompact(limit: Int = 15, topicPrefix: String = ""): String {
        val list = recent(limit, topicPrefix)
        if (list.isEmpty()) return "No IPC events recorded yet."
        val now = System.currentTimeMillis()
        return buildString {
            append("IPC Events (total=").append(totalPublished())
            val dropped = droppedCount()
            if (dropped > 0L) append(", dropped_low=").append(dropped)
            appendLine(", showing=${list.size}):")
            for (ev in list) {
                val ageSec = ((now - ev.ts) / 1000L).coerceAtLeast(0L)
                append("#").append(ev.seq).append(" ").append(ageSec).append("s ")
                    .append(ev.topic).append(" [").append(ev.source).append("]")
                if (ev.payload.isNotEmpty()) append(": ").append(ev.payload.replace('\n', ' ').take(120))
                append('\n')
            }
        }.trimEnd()
    }

    fun clearForTests() = synchronized(lock) {
        writeQueue.clear()
        criticalQueue.clear()
        lastCoalescedTs.clear()
        droppedLowPriority.set(0L)
        history.clear()
        _snapshot.value = emptyList()
        seqGen.set(0L)
    }
}
