package ai.antigem.data.automation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks estimated LLM tokens saved by using semantic accessibility pruning, UI diffing,
 * action bursts, and reusable macros instead of sending a screenshot per step.
 */
object TokenSavingsTracker {

    private const val AVG_SCREENSHOT_TOKENS = 1_600L

    data class Snapshot(
        val estimatedSavedTokens: Long = 0L,
        val compactReads: Int = 0,
        val diffReads: Int = 0,
        val macroRuns: Int = 0,
        val screenshotsAvoided: Int = 0,
        val screenshotsTaken: Int = 0
    ) {
        val avoidancePercent: Int
            get() {
                val total = screenshotsAvoided + screenshotsTaken
                return if (total == 0) 100 else ((screenshotsAvoided * 100) / total).coerceIn(0, 100)
            }
    }

    private val savedTokens = AtomicLong(0L)
    private val compactReads = AtomicInteger(0)
    private val diffReads = AtomicInteger(0)
    private val macroRuns = AtomicInteger(0)
    private val avoided = AtomicInteger(0)
    private val taken = AtomicInteger(0)

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun recordCompactTree(charCount: Int) {
        compactReads.incrementAndGet()
        avoided.incrementAndGet()
        val approxTokens = (charCount / 4L).coerceAtLeast(10L)
        savedTokens.addAndGet((AVG_SCREENSHOT_TOKENS - approxTokens).coerceAtLeast(200L))
        emit()
    }

    fun recordDiff(fullChars: Int, diffChars: Int) {
        diffReads.incrementAndGet()
        avoided.incrementAndGet()
        val fullTok = (fullChars / 4L).coerceAtLeast(1L)
        val diffTok = (diffChars / 4L).coerceAtLeast(1L)
        val saved = (AVG_SCREENSHOT_TOKENS - diffTok).coerceAtLeast(fullTok - diffTok).coerceAtLeast(100L)
        savedTokens.addAndGet(saved)
        emit()
    }

    fun recordMacroRun(stepCount: Int) {
        macroRuns.incrementAndGet()
        avoided.addAndGet(stepCount.coerceAtLeast(1))
        savedTokens.addAndGet(stepCount.coerceAtLeast(1) * AVG_SCREENSHOT_TOKENS)
        emit()
    }

    fun recordScreenshotTaken() {
        taken.incrementAndGet()
        emit()
    }

    fun summaryText(): String {
        val s = _snapshot.value
        return "Saved ~${s.estimatedSavedTokens} tokens (${s.avoidancePercent}% no-screenshot | diffs=${s.diffReads}, compact=${s.compactReads}, macros=${s.macroRuns}, shots=${s.screenshotsTaken})"
    }

    fun reset() {
        savedTokens.set(0L)
        compactReads.set(0)
        diffReads.set(0)
        macroRuns.set(0)
        avoided.set(0)
        taken.set(0)
        emit()
    }

    private fun emit() {
        _snapshot.value = Snapshot(
            estimatedSavedTokens = savedTokens.get(),
            compactReads = compactReads.get(),
            diffReads = diffReads.get(),
            macroRuns = macroRuns.get(),
            screenshotsAvoided = avoided.get(),
            screenshotsTaken = taken.get()
        )
    }
}
