package ai.antigem.data.ipc

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * In-process sub-millisecond pub/sub event bus for AntiGem Pro.
 * Replaces polling loops with instant coroutine wakeup across UI, MCP tools,
 * AccessibilityService screen watcher, QuotaWatcher, and multi-agent handoffs.
 * Persists recent events to `~/.agents/ipc/events.jsonl` so history survives restarts.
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
    private val seqGen = AtomicLong(0L)
    private val lock = Any()
    private val history = ArrayDeque<Event>(MAX_HISTORY)
    private var logFile: File? = null

    private val writeQueue = java.util.concurrent.LinkedBlockingQueue<String>(256)
    private var writerStarted = false

    private val _events = MutableSharedFlow<Event>(
        replay = 0,
        extraBufferCapacity = 64
    )
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private fun startWriterIfNeeded() {
        if (writerStarted) return
        writerStarted = true
        Thread({
            var writesSinceTrim = 0
            while (true) {
                val line = runCatching { writeQueue.take() }.getOrNull() ?: continue
                val f = synchronized(lock) { logFile } ?: continue
                runCatching {
                    f.appendText(line)
                    writesSinceTrim++
                    if (writesSinceTrim >= 64 && f.length() > 64_000L) {
                        writesSinceTrim = 0
                        val trimmed = synchronized(lock) {
                            history.joinToString("\n") { "${it.seq}\t${it.ts}\t${it.topic}\t${it.source}\t${it.payload}" } + "\n"
                        }
                        val tmp = File(f.parentFile, "${f.name}.tmp")
                        tmp.writeText(trimmed)
                        if (!tmp.renameTo(f)) { f.writeText(trimmed); tmp.delete() }
                    }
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
        synchronized(lock) {
            if (history.size >= MAX_HISTORY) history.removeFirst()
            history.addLast(ev)
        }
        // Never touch disk on the caller/main thread; skip high-frequency screen.content churn
        if (cleanTopic != "screen.content" && logFile != null) {
            writeQueue.offer("${ev.seq}\t${ev.ts}\t${ev.topic}\t${ev.source}\t${ev.payload}\n")
        }
        _events.tryEmit(ev)
        return ev
    }

    fun recent(limit: Int = 20, topicPrefix: String = ""): List<Event> = synchronized(lock) {
        val p = topicPrefix.trim().lowercase()
        val filtered = if (p.isEmpty()) history else history.filter { it.topic.lowercase().startsWith(p) }
        filtered.takeLast(limit.coerceIn(1, MAX_HISTORY))
    }

    fun totalPublished(): Long = seqGen.get()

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
            appendLine("IPC Events (total=${totalPublished()}, showing=${list.size}):")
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
        history.clear()
        seqGen.set(0L)
    }
}
