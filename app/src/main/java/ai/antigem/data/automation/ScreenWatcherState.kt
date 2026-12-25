package ai.antigem.data.automation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Event-driven, zero-LLM-token screen watcher fed by [AutomationAccessibilityService.onAccessibilityEvent].
 * Keeps a compact ring buffer of recent screen/window/notification transitions so agents can watch
 * the phone or wait for a trigger without polling screenshots.
 */
object ScreenWatcherState {

    data class EventRecord(
        val ts: Long,
        val displayId: Int,
        val type: String,
        val pkg: String,
        val text: String
    )

    private const val MAX_EVENTS = 64
    private val lock = Any()
    private val buffer = ArrayDeque<EventRecord>(MAX_EVENTS)

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    @Volatile var lastPackage: String = ""
        private set
    @Volatile var lastActivity: String = ""
        private set

    fun record(displayId: Int, type: String, pkg: String, text: String, activity: String = "") {
        val cleanText = SensitiveScreenRedactor.redactText(text.trim().replace('\n', ' ').take(160))
        val cleanPkg = pkg.trim().take(80)
        if (cleanPkg.isNotEmpty() && displayId == 0) lastPackage = cleanPkg
        if (activity.isNotBlank() && displayId == 0) lastActivity = activity.take(120)
        synchronized(lock) {
            if (buffer.size >= MAX_EVENTS) buffer.removeFirst()
            buffer.addLast(EventRecord(System.currentTimeMillis(), displayId, type, cleanPkg, cleanText))
        }
        ai.antigem.data.ipc.ProEventBus.publish("screen.$type", "[$cleanPkg] $cleanText", "a11y")
        WatchRuleStore.evaluate(cleanPkg, cleanText)
        _version.value = _version.value + 1L
    }

    fun recent(limit: Int = 15, displayId: Int? = null): List<EventRecord> = synchronized(lock) {
        val filtered = if (displayId == null) buffer else buffer.filter { it.displayId == displayId }
        filtered.takeLast(limit.coerceIn(1, MAX_EVENTS))
    }

    fun findMatchSince(sinceMs: Long, query: String, displayId: Int? = null): EventRecord? = synchronized(lock) {
        val q = query.trim().lowercase()
        buffer.lastOrNull { ev ->
            ev.ts >= sinceMs &&
                (displayId == null || ev.displayId == displayId) &&
                (q.isEmpty() || ev.text.lowercase().contains(q) || ev.pkg.lowercase().contains(q))
        }
    }

    fun formatCompact(limit: Int = 15, displayId: Int? = null): String {
        val events = recent(limit, displayId)
        if (events.isEmpty()) return "No screen events recorded yet."
        val now = System.currentTimeMillis()
        return buildString {
            appendLine("Watching (front=$lastPackage${if (lastActivity.isNotBlank()) "/$lastActivity" else ""}, events=${events.size}):")
            for (ev in events) {
                val ageSec = ((now - ev.ts) / 1000L).coerceAtLeast(0L)
                append("- ").append(ageSec).append("s ").append(ev.type)
                if (ev.pkg.isNotEmpty()) append(" [").append(ev.pkg).append(']')
                if (ev.text.isNotEmpty()) append(" \"").append(ev.text).append('"')
                append('\n')
            }
        }.trimEnd()
    }

    fun clearForTests() = synchronized(lock) {
        buffer.clear()
        lastPackage = ""
        lastActivity = ""
        _version.value = 0L
    }
}
