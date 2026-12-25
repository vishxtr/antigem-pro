package ai.antigem.data.automation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight event-driven UI macro recorder. While recording is active, captures
 * clicks/text/window transitions from [AutomationAccessibilityService] (zero overhead
 * when idle) and saves them straight into [UiMacroStore] as a reusable `android_batch`
 * JSON recipe available to all 5 coding agents.
 */
object MacroRecorder {

    data class RecordedStep(
        val tool: String,
        val argsJson: String
    )

    private const val MAX_STEPS = 30
    private val lock = Any()
    private val steps = ArrayList<RecordedStep>(MAX_STEPS)
    private var macroName: String = ""
    private var packageHint: String = ""

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    fun start(name: String, packageHint: String = ""): Boolean = synchronized(lock) {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        steps.clear()
        macroName = clean
        this.packageHint = packageHint.trim()
        _recording.value = true
        true
    }

    fun stepCount(): Int = synchronized(lock) { steps.size }

    private fun escapeJson(s: String): String = buildString(s.length + 8) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code >= 0x20) append(c)
            }
        }
    }

    fun onEvent(type: String, pkg: String, text: String) {
        if (!_recording.value) return
        val cleanText = escapeJson(SensitiveScreenRedactor.redactText(text.trim().replace('\n', ' ').take(60)))
        val step = when (type) {
            "click" -> if (cleanText.isNotBlank()) RecordedStep("tap", """{"text":"$cleanText"}""") else null
            "text" -> if (cleanText.isNotBlank()) RecordedStep("type_text", """{"text":"$cleanText"}""") else null
            "window" -> if (pkg.isNotBlank()) RecordedStep("wait_for", """{"text":"${escapeJson(pkg.substringAfterLast('.'))}"}""") else null
            else -> null
        } ?: return
        synchronized(lock) {
            if (steps.size >= MAX_STEPS) return
            if (packageHint.isBlank() && pkg.isNotBlank()) packageHint = pkg
            if (steps.lastOrNull() == step) return
            steps.add(step)
        }
    }

    /** Stops recording and saves captured steps into [UiMacroStore]. Returns saved summary or null if empty. */
    fun stopAndSave(): UiMacroStore.Macro? {
        val name: String
        val pkg: String
        val snapshot: List<RecordedStep>
        synchronized(lock) {
            if (!_recording.value) return null
            _recording.value = false
            name = macroName
            pkg = packageHint
            snapshot = steps.toList()
            steps.clear()
            macroName = ""
            packageHint = ""
        }
        if (snapshot.isEmpty()) return null
        val json = buildString {
            append('[')
            snapshot.forEachIndexed { idx, s ->
                if (idx > 0) append(',')
                append("{\"tool\":\"").append(s.tool).append("\",\"args\":").append(s.argsJson).append('}')
            }
            append(']')
        }
        return UiMacroStore.saveRawJson(
            name = name,
            description = "Recorded ${snapshot.size} step(s)",
            packageHint = pkg,
            actionsJson = json
        )
    }

    fun clearForTests() = synchronized(lock) {
        _recording.value = false
        steps.clear()
        macroName = ""
        packageHint = ""
    }
}
