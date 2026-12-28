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

    @Test
    fun adaptsNoiseFloorOnLoudNonSpeechNoise() {
        val d = FullDuplexBargeInMonitor.BargeInDetector(
            thresholdRms = 1_150.0,
            requiredSpeechFrames = 6,
            echoGuardMs = 350L
        )
        d.reset(nowMs = 0L)

        // Loud ceiling fan / hiss rejected by high ZCR must still raise noise floor EMA
        repeat(10) { i ->
            assertFalse(d.onFrame(rms = 1_300.0, nowMs = 400L + i * 20L, zcr = 0.60))
        }
        assertTrue("Expected noise floor > 1000.0, got ${d.currentNoiseFloorRms()}", d.currentNoiseFloorRms() > 1_000.0)
    }

    @Test
    fun turnEndDetectorHandlesHinglishAndBaseOverride() {
        val t = FullDuplexBargeInMonitor.TurnEndDetector()
        assertTrue(t.isIncomplete("aur"))
        assertTrue(t.isIncomplete("and"))
        assertTrue(t.isIncomplete("open file lekin"))
        assertTrue(t.isIncomplete("check karo matlab"))
        assertTrue(t.isIncomplete("wait,"))
        assertFalse(t.isIncomplete("open settings now"))

        // Scales above baseOverrideMs=1500 so Hinglish pauses are NOT ignored
        val scaled = t.requiredSilenceMs("aur", baseOverrideMs = 1_500L)
        assertTrue("Expected scaled >= 2700, got $scaled", scaled >= 2_700L)
        val normal = t.requiredSilenceMs("open settings now", baseOverrideMs = 1_500L)
        assertTrue("Expected normal == 1500, got $normal", normal == 1_500L)
    }

    @Test
    fun shouldReportThinkingClearsAfterAnswer() {
        val c = ai.antigem.data.jarvis.JarvisController
        assertTrue(c.shouldReportThinking(isBusy = true, turnSpoke = false, hasRunningTool = false))
        assertFalse(c.shouldReportThinking(isBusy = true, turnSpoke = true, hasRunningTool = false))
        assertTrue(c.shouldReportThinking(isBusy = true, turnSpoke = true, hasRunningTool = true))
        assertFalse(c.shouldReportThinking(isBusy = false, turnSpoke = false, hasRunningTool = true))
    }
}
