package ai.antigem.data.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullDuplexBargeInTest {

    @Test
    fun ignoresSilenceAndShortSpikes() {
        val d = FullDuplexBargeInMonitor.BargeInDetector(
            thresholdRms = 900.0,
            requiredSpeechFrames = 6,
            echoGuardMs = 350L
        )
        d.reset(nowMs = 1_000L)

        // Silence after guard window
        repeat(10) { i -> assertFalse(d.onFrame(150.0, 1_500L + i * 20L)) }

        // Short 3-frame cough/click spike (< 6 required)
        assertFalse(d.onFrame(1_800.0, 1_800L))
        assertFalse(d.onFrame(1_800.0, 1_820L))
        assertFalse(d.onFrame(1_800.0, 1_840L))
        assertFalse(d.onFrame(100.0, 1_860L)) // resets streak
    }

    @Test
    fun ignoresInitialSpeakerEchoGuardWindow() {
        val d = FullDuplexBargeInMonitor.BargeInDetector(
            thresholdRms = 900.0,
            requiredSpeechFrames = 4,
            echoGuardMs = 350L
        )
        d.reset(nowMs = 0L)
        repeat(10) { i ->
            assertFalse(d.onFrame(2_500.0, i * 20L)) // within 0..180ms (< 350ms)
        }
    }

    @Test
    fun triggersExactlyOnceOnSustainedSpeechAfterGuard() {
        val d = FullDuplexBargeInMonitor.BargeInDetector(
            thresholdRms = 900.0,
            requiredSpeechFrames = 6,
            echoGuardMs = 350L
        )
        d.reset(nowMs = 0L)

        var firedCount = 0
        for (i in 0 until 12) {
            if (d.onFrame(1_600.0, 400L + i * 20L)) firedCount++
        }
        assertTrue(firedCount == 1)
    }
}
