package ai.antigem.data.pro

import ai.antigem.data.automation.UiTreeDiff

/**
 * Deterministic Plan -> Act -> Verify helper for autonomous phone-agent steps.
 * Compares pre/post Accessibility UI trees (via Rust `diffUiTrees` when loaded)
 * without taking screenshots, and decides whether to advance, retry, or escalate.
 */
object AutonomousGoalLoop {

    enum class StepStatus { VERIFIED, CHANGED_UNEXPECTED, NO_CHANGE, EMPTY_TREE }

    data class Verification(
        val status: StepStatus,
        val diffSummary: String,
        val changedRatioPercent: Int,
        val nextActionHint: String
    )

    fun evaluateTransition(
        beforeTree: String,
        afterTree: String,
        expectedSubstring: String = ""
    ): Verification {
        val after = afterTree.trim()
        if (after.isEmpty()) {
            return Verification(
                status = StepStatus.EMPTY_TREE,
                diffSummary = "Accessibility tree is empty.",
                changedRatioPercent = 0,
                nextActionHint = "escalate_ocr_or_screenshot"
            )
        }
        val before = beforeTree.trim()
        val diff = (AntiproRustCore.diffUiTreesOrNull(before, after, 60)
            ?: UiTreeDiff.diff(before, after)).orEmpty()
        val changed = before != after && diff.isNotBlank()
        val ratio = if (after.isNotEmpty()) ((diff.length * 100) / after.length).coerceIn(0, 100) else 0
        val needle = expectedSubstring.trim()

        if (needle.isNotEmpty()) {
            val found = after.contains(needle, ignoreCase = true)
            return if (found) {
                Verification(
                    status = StepStatus.VERIFIED,
                    diffSummary = diff.take(400),
                    changedRatioPercent = ratio,
                    nextActionHint = "continue"
                )
            } else if (!changed) {
                Verification(
                    status = StepStatus.NO_CHANGE,
                    diffSummary = "Screen did not change; '$needle' not visible.",
                    changedRatioPercent = 0,
                    nextActionHint = "retry_or_scroll"
                )
            } else {
                Verification(
                    status = StepStatus.CHANGED_UNEXPECTED,
                    diffSummary = diff.take(400),
                    changedRatioPercent = ratio,
                    nextActionHint = "replan_from_diff"
                )
            }
        }

        return if (changed) {
            Verification(
                status = StepStatus.VERIFIED,
                diffSummary = diff.take(400),
                changedRatioPercent = ratio,
                nextActionHint = "continue"
            )
        } else {
            Verification(
                status = StepStatus.NO_CHANGE,
                diffSummary = "No visible UI tree change.",
                changedRatioPercent = 0,
                nextActionHint = "retry_or_back"
            )
        }
    }
}
