package ai.antigem.data.pro

import java.io.File
import java.util.UUID

/**
 * Lightweight local OpenTelemetry-compatible tracing store (`langfuse` / `phoenix` pattern).
 *
 * Zero Docker / cloud dependency — ring-buffered in memory + appended to
 * `~/.agents/traces/traces.jsonl`. Computes p50/p95 end-to-end latency and exports clean
 * OTLP JSON so users can inspect voice/LLM/tool bottlenecks right on device or on a PC.
 */
object AgentTraceStore {

    data class SpanRecord(
        val traceId: String,
        val name: String,
        val provider: String,
        val sttMs: Long = 0L,
        val llmTtftMs: Long = 0L,
        val toolMs: Long = 0L,
        val ttsFirstAudioMs: Long = 0L,
        val totalMs: Long = 0L,
        val tokensIn: Int = 0,
        val tokensOut: Int = 0,
        val ok: Boolean = true,
        val error: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    )

    data class LatencySummary(
        val count: Int,
        val errorCount: Int,
        val p50TotalMs: Long,
        val p95TotalMs: Long,
        val totalTokensIn: Long,
        val totalTokensOut: Long
    )

    private const val MAX_SPANS = 200
    private val lock = Any()
    private val spans = ArrayList<SpanRecord>(64)
    private var file: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/traces").apply { mkdirs() }
        file = File(dir, "traces.jsonl")
        loadLocked()
    }

    fun record(
        name: String,
        provider: String = "local",
        sttMs: Long = 0L,
        llmTtftMs: Long = 0L,
        toolMs: Long = 0L,
        ttsFirstAudioMs: Long = 0L,
        totalMs: Long = sttMs + llmTtftMs + toolMs + ttsFirstAudioMs,
        tokensIn: Int = 0,
        tokensOut: Int = 0,
        ok: Boolean = true,
        error: String = ""
    ): SpanRecord = synchronized(lock) {
        val span = SpanRecord(
            traceId = UUID.randomUUID().toString().replace("-", "").take(16),
            name = name.trim().take(80),
            provider = provider.trim().take(40).ifEmpty { "local" },
            sttMs = sttMs.coerceAtLeast(0L),
            llmTtftMs = llmTtftMs.coerceAtLeast(0L),
            toolMs = toolMs.coerceAtLeast(0L),
            ttsFirstAudioMs = ttsFirstAudioMs.coerceAtLeast(0L),
            totalMs = totalMs.coerceAtLeast(0L),
            tokensIn = tokensIn.coerceAtLeast(0),
            tokensOut = tokensOut.coerceAtLeast(0),
            ok = ok,
            error = error.take(200),
            timestampMs = System.currentTimeMillis()
        )
        spans.add(span)
        while (spans.size > MAX_SPANS) spans.removeAt(0)
        appendLocked(span)
        span
    }

    fun recent(limit: Int = 20): List<SpanRecord> = synchronized(lock) {
        spans.takeLast(limit.coerceIn(1, MAX_SPANS)).reversed()
    }

    fun summarize(): LatencySummary = synchronized(lock) {
        if (spans.isEmpty()) return@synchronized LatencySummary(0, 0, 0L, 0L, 0L, 0L)
        val sorted = spans.map { it.totalMs }.sorted()
        fun pct(p: Double): Long {
            val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.lastIndex)
            return sorted[idx]
        }
        LatencySummary(
            count = spans.size,
            errorCount = spans.count { !it.ok },
            p50TotalMs = pct(0.50),
            p95TotalMs = pct(0.95),
            totalTokensIn = spans.sumOf { it.tokensIn.toLong() },
            totalTokensOut = spans.sumOf { it.tokensOut.toLong() }
        )
    }

    /** Pure-Kotlin OTLP-compatible JSON export (safe in Android and JVM unit tests). */
    fun exportOtlpJson(limit: Int = 50): String = synchronized(lock) {
        val slice = spans.takeLast(limit.coerceIn(1, MAX_SPANS))
        val sb = StringBuilder(slice.size * 180 + 128)
        sb.append("""{"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"antigem-pro"}}]},"scopeSpans":[{"spans":[""")
        slice.forEachIndexed { idx, s ->
            if (idx > 0) sb.append(',')
            val startNs = s.timestampMs * 1_000_000L
            val endNs = startNs + s.totalMs * 1_000_000L
            sb.append("""{"traceId":"""").append(esc(s.traceId))
                .append("""","name":"""").append(esc(s.name))
                .append("""","startTimeUnixNano":"""").append(startNs)
                .append("""","endTimeUnixNano":"""").append(endNs)
                .append("""","status":{"code":""" + if (s.ok) 1 else 2)
                .append("""},"attributes":[{"key":"provider","value":{"stringValue":"""").append(esc(s.provider))
                .append(""""}},{"key":"stt_ms","value":{"intValue":""" + s.sttMs)
                .append("""}},{"key":"llm_ttft_ms","value":{"intValue":""" + s.llmTtftMs)
                .append("""}},{"key":"tool_ms","value":{"intValue":""" + s.toolMs)
                .append("""}},{"key":"tts_first_audio_ms","value":{"intValue":""" + s.ttsFirstAudioMs)
                .append("""}},{"key":"tokens_in","value":{"intValue":""" + s.tokensIn)
                .append("""}},{"key":"tokens_out","value":{"intValue":""" + s.tokensOut)
                .append("}}]}")
        }
        sb.append("]}]}]}")
        sb.toString()
    }

    fun clearForTests() = synchronized(lock) {
        spans.clear()
        file = null
    }

    private fun esc(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", " ")

    private fun appendLocked(s: SpanRecord) {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val line = """{"trace_id":"${esc(s.traceId)}","name":"${esc(s.name)}","provider":"${esc(s.provider)}","stt_ms":${s.sttMs},"llm_ttft_ms":${s.llmTtftMs},"tool_ms":${s.toolMs},"tts_first_audio_ms":${s.ttsFirstAudioMs},"total_ms":${s.totalMs},"tokens_in":${s.tokensIn},"tokens_out":${s.tokensOut},"ok":${s.ok},"ts":${s.timestampMs}}""" + "\n"
            f.appendText(line, Charsets.UTF_8)
        } catch (_: Throwable) {
            // Best-effort trace append
        }
    }

    private fun loadLocked() {
        spans.clear()
        val f = file ?: return
        if (!f.isFile) return
        try {
            fun strField(line: String, key: String): String =
                Regex(""""$key":"([^"]*)"""").find(line)?.groupValues?.getOrNull(1).orEmpty()
            fun longField(line: String, key: String): Long =
                Regex(""""$key":(-?\d+)""").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            fun boolField(line: String, key: String): Boolean =
                Regex(""""$key":(true|false)""").find(line)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull() ?: true

            f.readLines(Charsets.UTF_8).takeLast(MAX_SPANS).forEach { line ->
                val name = strField(line, "name")
                if (name.isEmpty()) return@forEach
                spans.add(
                    SpanRecord(
                        traceId = strField(line, "trace_id").ifEmpty { "loaded" },
                        name = name,
                        provider = strField(line, "provider").ifEmpty { "local" },
                        sttMs = longField(line, "stt_ms"),
                        llmTtftMs = longField(line, "llm_ttft_ms"),
                        toolMs = longField(line, "tool_ms"),
                        ttsFirstAudioMs = longField(line, "tts_first_audio_ms"),
                        totalMs = longField(line, "total_ms"),
                        tokensIn = longField(line, "tokens_in").toInt(),
                        tokensOut = longField(line, "tokens_out").toInt(),
                        ok = boolField(line, "ok"),
                        timestampMs = longField(line, "ts")
                    )
                )
            }
        } catch (_: Throwable) {
            // Best-effort trace restore
        }
    }
}
