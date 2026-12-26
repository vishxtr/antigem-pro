package ai.antigem.data.pro

import ai.antigem.data.voice.FullDuplexBargeInMonitor
import ai.antigem.data.voice.LowBandwidthPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class V21LowBandwidthTest {

    @Test
    fun pcmFrameBatcherCutsWebSocketFramesByEightX() {
        // 160 ms @ 16 kHz = 2560 samples = 8 * 320-sample (20 ms) frames
        val batcher = LowBandwidthPolicy.PcmFrameBatcher(sampleRateHz = 16_000, batchDurationMs = 160)
        assertEquals(2_560, batcher.targetSamples)
        val frame = ShortArray(320) { 100 }
        for (i in 1..7) {
            assertNull("Expected buffering on frame $i", batcher.append(frame, frame.size))
        }
        val batch = batcher.append(frame, frame.size)
        assertNotNull(batch)
        assertEquals(2_560, batch!!.size)

        // Partial tail flushes cleanly
        assertNull(batcher.append(frame, 100))
        val flushed = batcher.flush()
        assertNotNull(flushed)
        assertEquals(100, flushed!!.size)
    }

    @Test
    fun backoffMathAndRetryClassifierAreAccurate() {
        assertEquals(1_000L, LowBandwidthPolicy.backoffDelayMs(0))
        assertEquals(2_000L, LowBandwidthPolicy.backoffDelayMs(1))
        assertEquals(4_000L, LowBandwidthPolicy.backoffDelayMs(2))
        assertEquals(8_000L, LowBandwidthPolicy.backoffDelayMs(3))
        assertEquals(15_000L, LowBandwidthPolicy.backoffDelayMs(4))
        assertEquals(15_000L, LowBandwidthPolicy.backoffDelayMs(9))

        assertTrue(LowBandwidthPolicy.isRetryableHttpCode(429))
        assertTrue(LowBandwidthPolicy.isRetryableHttpCode(503))
        assertFalse(LowBandwidthPolicy.isRetryableHttpCode(400))
        assertFalse(LowBandwidthPolicy.isRetryableHttpCode(401))
        assertTrue(LowBandwidthPolicy.isRetryableException(SocketTimeoutException("slow link")))
        assertFalse(LowBandwidthPolicy.isRetryableException(IllegalArgumentException("bad input")))
    }

    @Test
    fun zcrDeadzoneIgnoresDcOffsetNoise() {
        val tinyNoise = ShortArray(320) { if (it % 2 == 0) 1 else -1 }
        assertEquals(0.0, FullDuplexBargeInMonitor.computeZcr(tinyNoise, tinyNoise.size), 0.0001)
    }

    @Test
    fun toolOutputTrimmerCountsUtf8BytesForHindiText() {
        ToolOutputTrimmer.resetSavingsStats()
        val raw = buildString {
            appendLine("> Task :app:preBuild UP-TO-DATE")
            repeat(10) { appendLine("Downloading हिन्दी पैकेज डेटा उदाहरण $it") }
            appendLine("e: Main.kt:1 Error")
        }
        val out = ToolOutputTrimmer.compressCommandOutput("./gradlew assemble", raw, 2000)
        val expectedSaved = raw.toByteArray(Charsets.UTF_8).size - out.toByteArray(Charsets.UTF_8).size
        assertTrue(expectedSaved > (raw.length - out.length)) // Devanagari is 3 bytes/char in UTF-8
        assertEquals(expectedSaved.toLong(), ToolOutputTrimmer.totalSavedBytes())
    }
}
