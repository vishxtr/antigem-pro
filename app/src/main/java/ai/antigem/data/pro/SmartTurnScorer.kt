package ai.antigem.data.pro

import java.util.Locale

/**
 * `pipecat` Smart-Turn-inspired semantic end-of-turn scorer for full-duplex EN + Hinglish + Hindi voice.
 *
 * Reduces accidental mid-thought cutoffs by distinguishing trailing continuation cues
 * ("and", "wait", "aur", "matlab", "ruko", "और", "तो", "...", ",") from complete utterances.
 */
object SmartTurnScorer {

    enum class TurnVerdict {
        WAIT_MORE,
        LIKELY_DONE,
        DONE_NOW
    }

    data class TurnDecision(
        val verdict: TurnVerdict,
        val confidence: Float,
        val recommendedExtraWaitMs: Int,
        val reason: String
    )

    private val CONTINUATION_WORDS = setOf(
        // English
        "and", "or", "but", "so", "because", "if", "then", "also", "wait", "um", "uh",
        "like", "to", "for", "with", "of", "the", "a", "an", "that", "which", "when",
        // Hinglish
        "aur", "ya", "lekin", "matlab", "ruko", "phir", "toh", "kyunki", "agar", "ki", "mein", "ka", "ke",
        // Hindi Devanagari
        "और", "या", "लेकिन", "मतलब", "रुको", "फिर", "तो", "क्योंकि", "अगर", "कि", "में", "का", "के"
    )

    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun score(partialTranscript: String, silenceMs: Long, baseEndSilenceMs: Long = 520L): TurnDecision {
        val text = partialTranscript.trim()
        if (text.isEmpty()) {
            return TurnDecision(TurnVerdict.WAIT_MORE, 0.2f, 250, "empty_transcript")
        }

        val lastChar = text.last()
        val hasContinuationPunct = text.endsWith("...") || text.endsWith("…") || lastChar == ',' || lastChar == ':' || lastChar == ';' || lastChar == '-'
        val hasTerminalPunct = !hasContinuationPunct && (lastChar == '.' || lastChar == '?' || lastChar == '!' || lastChar == '।')

        val words = text.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val lastWord = words.lastOrNull()
            ?.lowercase(Locale.US)
            ?.trim { it == ',' || it == '.' || it == '?' || it == '!' || it == ':' || it == ';' }
            .orEmpty()
        val endsWithContinuation = lastWord in CONTINUATION_WORDS

        if (hasTerminalPunct && silenceMs >= (baseEndSilenceMs * 0.7).toLong()) {
            return TurnDecision(TurnVerdict.DONE_NOW, 0.96f, 0, "terminal_punct")
        }

        if ((hasContinuationPunct || endsWithContinuation) && silenceMs < baseEndSilenceMs + 650L) {
            return TurnDecision(
                verdict = TurnVerdict.WAIT_MORE,
                confidence = 0.85f,
                recommendedExtraWaitMs = 450,
                reason = if (hasContinuationPunct) "continuation_punct" else "continuation_word:$lastWord"
            )
        }

        if (silenceMs >= baseEndSilenceMs) {
            return TurnDecision(TurnVerdict.DONE_NOW, 0.88f, 0, "silence_threshold_met")
        }

        if (silenceMs >= (baseEndSilenceMs * 0.65).toLong() && words.size >= 3 && !endsWithContinuation) {
            return TurnDecision(TurnVerdict.LIKELY_DONE, 0.72f, 120, "clause_complete")
        }

        return TurnDecision(TurnVerdict.WAIT_MORE, 0.50f, 200, "speaking_or_short_pause")
    }
}
