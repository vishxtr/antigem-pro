package ai.antigem.data.audio.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FastStartTtsV43Test {

    @Test
    fun splitForFastStart_returnsEmptyForBlank() {
        assertTrue(NeuTtsEngine.splitForFastStart("").isEmpty())
        assertTrue(NeuTtsEngine.splitForFastStart("   \n\t  ").isEmpty())
    }

    @Test
    fun splitForFastStart_keepsShortTextAsSingleChunk() {
        val text = "Hello, I am ready to help you right now."
        assertEquals(listOf(text), NeuTtsEngine.splitForFastStart(text, firstChunkChars = 64))
    }

    @Test
    fun splitForFastStart_splitsShortFirstSentenceThenBalancedTail() {
        val text = "Sure thing, I got it. Here is the full detailed explanation of the optimization plan and how every piece fits together cleanly across the pipeline."
        val parts = NeuTtsEngine.splitForFastStart(text, firstChunkChars = 64, nextChunkChars = 80)
        assertTrue("Expected multiple chunks, got ${parts.size}", parts.size >= 3)
        assertEquals("Sure thing, I got it.", parts[0])
        assertTrue("Tail chunks must stay <= 80 chars", parts.drop(1).all { it.length <= 80 })
        val rejoined = parts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        assertEquals(text, rejoined)
    }

    @Test
    fun splitForFastStart_splitsAtCommaClauseWhenNoPeriodInFirstChunk() {
        val text = "Alright, checking your Moto G54 voice pipeline right now and verifying every single latency stage end to end."
        val parts = NeuTtsEngine.splitForFastStart(text, firstChunkChars = 48, nextChunkChars = 80)
        assertTrue(parts.size >= 2)
        assertTrue("First chunk should be short (<= 48), got ${parts[0].length}: '${parts[0]}'", parts[0].length <= 48)
    }

    @Test
    fun splitForFastStart_handlesLongUnbrokenWordWithoutDroppingChars() {
        val long = "A".repeat(150)
        val parts = NeuTtsEngine.splitForFastStart(long, firstChunkChars = 40, nextChunkChars = 64)
        assertEquals(long, parts.joinToString(""))
        assertTrue(parts.first().length <= 40)
    }
}
