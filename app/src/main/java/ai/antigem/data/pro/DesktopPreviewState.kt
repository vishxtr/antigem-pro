package ai.antigem.data.pro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Reactive state holder for the on-demand Linux desktop (`DISPLAY=:0`) mini live preview window.
 *
 * Pure Kotlin (zero Android runtime dependency) so updates from `UnixIpcServer` and
 * `antipro-desktop` MCP tool calls work seamlessly in Compose UI and JVM unit tests.
 */
object DesktopPreviewState {

    data class Snapshot(
        val active: Boolean = false,
        val visible: Boolean = false,
        val liveEnabled: Boolean = true,
        val display: String = ":0",
        val lastAction: String = "idle",
        val lastFramePath: String = "",
        val elementCount: Int = 0,
        val updatedAtMs: Long = 0L
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    fun update(
        active: Boolean,
        lastAction: String,
        framePath: String? = null,
        elementCount: Int? = null,
        display: String? = null,
        autoShow: Boolean = true
    ) {
        val cur = _state.value
        val cleanAction = lastAction.trim().take(80).ifEmpty { cur.lastAction }
        val cleanPath = framePath?.trim()?.take(300) ?: cur.lastFramePath
        _state.value = cur.copy(
            active = active,
            visible = if (active && autoShow) true else if (!active) false else cur.visible,
            display = display?.trim()?.take(16)?.ifEmpty { cur.display } ?: cur.display,
            lastAction = cleanAction,
            lastFramePath = cleanPath,
            elementCount = elementCount?.coerceAtLeast(0) ?: cur.elementCount,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    fun setVisible(visible: Boolean) {
        _state.value = _state.value.copy(visible = visible)
    }

    fun toggleLive() {
        _state.value = _state.value.copy(liveEnabled = !_state.value.liveEnabled)
    }

    fun reset() {
        _state.value = Snapshot()
    }
}
