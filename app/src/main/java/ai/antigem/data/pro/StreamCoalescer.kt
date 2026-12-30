package ai.antigem.data.pro

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform

/**
 * Throttles high-frequency token/text streams to a steady UI frame budget
 * (default 33 ms ≈ 30 Hz, or 16 ms ≈ 60 Hz) so Compose LazyColumn + Markdown
 * parsing stays smooth on 120 Hz LCD screens without dropping frames on every token.
 *
 * Always emits the final value without losing trailing text.
 */
object StreamCoalescer {

    const val DEFAULT_INTERVAL_MS = 33L
    const val HIGH_FPS_INTERVAL_MS = 16L

    /** Returns a flow that emits at most once per [intervalMs], always keeping the latest item. */
    fun <T> coalesce(source: Flow<T>, intervalMs: Long = DEFAULT_INTERVAL_MS): Flow<T> {
        val safeInterval = intervalMs.coerceIn(1L, 1_000L)
        return source.conflate().transform { value ->
            emit(value)
            delay(safeInterval)
        }
    }

    /** Pure-Kotlin gate helper for callback-based stream emitters. */
    class Gate(private val intervalMs: Long = DEFAULT_INTERVAL_MS) {
        private val safeInterval = intervalMs.coerceIn(1L, 1_000L)
        @Volatile private var lastEmitMs = 0L

        /** True when enough time has elapsed (or [forceFinal] is true) to push a UI update. */
        fun shouldEmit(nowMs: Long, forceFinal: Boolean = false): Boolean {
            if (forceFinal) {
                lastEmitMs = nowMs
                return true
            }
            val elapsed = nowMs - lastEmitMs
            if (lastEmitMs == 0L || elapsed < 0L || elapsed >= safeInterval) {
                lastEmitMs = nowMs
                return true
            }
            return false
        }

        fun reset() {
            lastEmitMs = 0L
        }
    }
}
