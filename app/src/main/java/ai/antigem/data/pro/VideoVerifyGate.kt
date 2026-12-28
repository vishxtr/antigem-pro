package ai.antigem.data.pro

/**
 * Transcription-verify gate for generated or edited videos.
 * Checks transcript presence, speaking pace (WPM), required keyword coverage,
 * repeated stutter lines, and silence ratio before publishing.
 */
object VideoVerifyGate {

    data class VerifyResult(
        val passed: Boolean,
        val wordCount: Int,
        val wordsPerMinute: Int,
        val missingKeywords: List<String>,
        val issues: List<String>
    ) {
        fun formatReport(): String = buildString {
            append(if (passed) "PASS" else "FAIL")
            append(" · $wordCount words (~$wordsPerMinute WPM)")
            if (missingKeywords.isNotEmpty()) append(" · Missing: ${missingKeywords.joinToString()}")
            if (issues.isNotEmpty()) append(" · Issues: ${issues.joinToString("; ")}")
        }
    }

    fun verify(
        transcript: String,
        durationSeconds: Double,
        requiredKeywords: List<String> = emptyList(),
        silenceSeconds: Double = 0.0
    ): VerifyResult {
        val issues = ArrayList<String>()
        val clean = transcript.trim()
        val words = if (clean.isEmpty()) emptyList() else clean.split(Regex("""\s+""")).filter { it.isNotBlank() }
        val safeDuration = if (durationSeconds.isFinite()) durationSeconds else 0.0
        val wpm = if (safeDuration > 1.0) ((words.size / safeDuration) * 60.0).toInt() else 0

        if (words.isEmpty()) {
            issues.add("empty transcript")
        }
        if (safeDuration <= 0.0) {
            issues.add("invalid duration")
        } else {
            if (wpm in 1..69) issues.add("pace too slow ($wpm WPM)")
            if (wpm > 220) issues.add("pace too fast ($wpm WPM)")
            val safeSilence = if (silenceSeconds.isFinite()) silenceSeconds.coerceIn(0.0, safeDuration) else 0.0
            val silenceRatio = (safeSilence / safeDuration).coerceIn(0.0, 1.0)
            if (silenceRatio > 0.35) issues.add("high silence ratio (${(silenceRatio * 100).toInt()}%)")
        }

        val lower = clean.lowercase()
        val missing = requiredKeywords
            .map { it.trim() }
            .filter { it.isNotEmpty() && !lower.contains(it.lowercase()) }
        if (missing.isNotEmpty()) {
            issues.add("missing required keyword(s)")
        }

        // Detect obvious stutter/loop (same sentence/line repeated 3+ times)
        val lineCounts = clean.lineSequence()
            .map { it.trim().lowercase() }
            .filter { it.length >= 12 }
            .groupingBy { it }
            .eachCount()
        if (lineCounts.values.any { it >= 3 }) {
            issues.add("repeated transcript loop detected")
        }

        return VerifyResult(
            passed = issues.isEmpty(),
            wordCount = words.size,
            wordsPerMinute = wpm,
            missingKeywords = missing,
            issues = issues
        )
    }
}
