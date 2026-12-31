package ai.antigem.data.pro

import java.io.File
import java.util.Locale

/**
 * `MobiAgent` (`agent_rr`) Record & Replay + `AppAgentX` "Learn by Watching" +
 * `open-jarvis` Tutorial Highlight Guide store.
 *
 * Captures verified multi-step UI action sequences as deterministic macros so Jarvis can
 * replay common phone workflows in sub-second time at ~0 LLM tokens, or guide the user
 * step-by-step in Tutorial mode for sensitive actions.
 */
object MacroReplayStore {

    enum class StepKind(val id: String) {
        OPEN_APP("open_app"),
        DEEP_LINK("deep_link"),
        TAP("tap"),
        TYPE("type"),
        SWIPE("swipe"),
        WAIT_MS("wait_ms"),
        ASSERT_TEXT("assert_text");

        companion object {
            fun fromId(raw: String?): StepKind =
                entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: TAP
        }
    }

    data class MacroStep(
        val kind: StepKind,
        val target: String,
        val value: String = "",
        val hint: String = ""
    )

    data class Macro(
        val id: String,
        val title: String,
        val packageName: String,
        val steps: List<MacroStep>,
        val successCount: Int = 0,
        val failCount: Int = 0,
        val updatedAtMs: Long = System.currentTimeMillis()
    ) {
        val isHealthy: Boolean
            get() = failCount == 0 || successCount >= failCount * 2
    }

    private val lock = Any()
    private val macros = LinkedHashMap<String, Macro>()
    private var file: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        file = File(homeDir, ".agents/macros.tsv")
        loadLocked()
    }

    fun save(
        id: String,
        title: String,
        packageName: String,
        steps: List<MacroStep>
    ): Macro = synchronized(lock) {
        val key = id.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "_")
        require(key.isNotEmpty() && steps.isNotEmpty()) { "macro id and steps required" }
        val existing = macros[key]
        val macro = Macro(
            id = key,
            title = title.trim().ifEmpty { key },
            packageName = packageName.trim(),
            steps = steps.take(40),
            successCount = existing?.successCount ?: 0,
            failCount = existing?.failCount ?: 0,
            updatedAtMs = System.currentTimeMillis()
        )
        macros[key] = macro
        persistLocked()
        macro
    }

    fun get(id: String): Macro? = synchronized(lock) {
        macros[id.trim().lowercase(Locale.US)]
    }

    fun list(): List<Macro> = synchronized(lock) {
        macros.values.sortedByDescending { it.updatedAtMs }
    }

    fun recordOutcome(id: String, success: Boolean) = synchronized(lock) {
        val key = id.trim().lowercase(Locale.US)
        val m = macros[key] ?: return@synchronized
        macros[key] = if (success) {
            m.copy(successCount = m.successCount + 1, updatedAtMs = System.currentTimeMillis())
        } else {
            m.copy(failCount = m.failCount + 1, updatedAtMs = System.currentTimeMillis())
        }
        persistLocked()
    }

    /** Formats a safe step-by-step Tutorial / Coach walkthrough (`open-jarvis` pattern). */
    fun buildTutorialGuide(id: String): String = synchronized(lock) {
        val m = macros[id.trim().lowercase(Locale.US)] ?: return@synchronized "No macro found for '$id'."
        buildString {
            append("Tutorial: ").append(m.title).append(" (").append(m.steps.size).append(" steps)\n")
            m.steps.forEachIndexed { idx, s ->
                val desc = s.hint.ifBlank {
                    when (s.kind) {
                        StepKind.OPEN_APP -> "Open ${s.target}"
                        StepKind.DEEP_LINK -> "Open link ${s.target}"
                        StepKind.TAP -> "Tap '${s.target}'"
                        StepKind.TYPE -> "Type '${s.value}' into '${s.target}'"
                        StepKind.SWIPE -> "Swipe ${s.target}"
                        StepKind.WAIT_MS -> "Wait ${s.target} ms"
                        StepKind.ASSERT_TEXT -> "Confirm '${s.target}' appears on screen"
                    }
                }
                append(idx + 1).append(". ").append(desc).append('\n')
            }
        }.trimEnd()
    }

    fun clearForTests() = synchronized(lock) {
        macros.clear()
        file = null
    }

    private fun clean(s: String): String =
        s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').replace(';', ',').replace('|', '/').trim()

    private fun encodeSteps(steps: List<MacroStep>): String =
        steps.joinToString(";") { s ->
            "${s.kind.id}|${clean(s.target)}|${clean(s.value)}|${clean(s.hint)}"
        }

    private fun decodeSteps(raw: String): List<MacroStep> =
        raw.split(';').mapNotNull { chunk ->
            if (chunk.isBlank()) return@mapNotNull null
            val p = chunk.split('|')
            if (p.size < 2) return@mapNotNull null
            MacroStep(
                kind = StepKind.fromId(p[0]),
                target = p[1],
                value = p.getOrNull(2).orEmpty(),
                hint = p.getOrNull(3).orEmpty()
            )
        }

    private fun loadLocked() {
        macros.clear()
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            f.forEachLine(Charsets.UTF_8) { line ->
                val p = line.split('\t')
                if (p.size < 7) return@forEachLine
                val steps = decodeSteps(p[3])
                if (steps.isEmpty()) return@forEachLine
                macros[p[0]] = Macro(
                    id = p[0],
                    title = p[1],
                    packageName = p[2],
                    steps = steps,
                    successCount = p[4].toIntOrNull() ?: 0,
                    failCount = p[5].toIntOrNull() ?: 0,
                    updatedAtMs = p[6].toLongOrNull() ?: 0L
                )
            }
        }
    }

    private fun persistLocked() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val text = buildString {
                for (m in macros.values) {
                    append(clean(m.id)).append('\t')
                        .append(clean(m.title)).append('\t')
                        .append(clean(m.packageName)).append('\t')
                        .append(encodeSteps(m.steps)).append('\t')
                        .append(m.successCount).append('\t')
                        .append(m.failCount).append('\t')
                        .append(m.updatedAtMs).append('\n')
                }
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            tmp.renameTo(f)
        }
    }
}
