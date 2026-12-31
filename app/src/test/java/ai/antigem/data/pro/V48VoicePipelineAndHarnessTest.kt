package ai.antigem.data.pro

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class V48VoicePipelineAndHarnessTest {

    @Before
    fun setUp() {
        HardwareControlStore.clearForTests()
    }

    @After
    fun tearDown() {
        HardwareControlStore.clearForTests()
    }

    @Test
    fun allVoicePipelinePresetsTuneAudioParametersDistinctly() {
        assertTrue(HardwareControlStore.applyVoicePreset(HardwareControlStore.VoicePipelinePreset.QUIET_ROOM).isSuccess)
        val quiet = HardwareControlStore.current()
        assertEquals(2.10f, quiet.micGain, 1e-4f)
        assertTrue(quiet.agcEnabled)

        assertTrue(HardwareControlStore.applyVoicePreset(HardwareControlStore.VoicePipelinePreset.NOISY_STREET).isSuccess)
        val noisy = HardwareControlStore.current()
        assertEquals(HardwareControlStore.AudioSourceMode.COMM, noisy.audioSource)
        assertTrue(quiet.micGain > noisy.micGain)
        assertTrue(noisy.vadThreshold > quiet.vadThreshold)

        assertTrue(HardwareControlStore.applyVoicePreset(HardwareControlStore.VoicePipelinePreset.STUDIO_ACCURACY).isSuccess)
        val studio = HardwareControlStore.current()
        assertTrue(studio.longTurnSilenceMs >= 800L)

        assertTrue(HardwareControlStore.applyVoicePreset(HardwareControlStore.VoicePipelinePreset.LIVE_DUPLEX).isSuccess)
        val live = HardwareControlStore.current()
        assertEquals(340L, live.shortTurnSilenceMs)
    }

    @Test
    fun autonomousGoalLoopVerifiesAndEscalatesCorrectly() {
        val before = "[e1] btn \"Search\"\n[e2] txt \"Home\""
        val after = "[e1] btn \"Search\"\n[e2] txt \"Rahul\"\n[e3] btn \"Send\""
        val ok = AutonomousGoalLoop.evaluateTransition(before, after, "Send")
        assertEquals(AutonomousGoalLoop.StepStatus.VERIFIED, ok.status)
        assertEquals("continue", ok.nextActionHint)

        val same = AutonomousGoalLoop.evaluateTransition(before, before, "Send")
        assertEquals(AutonomousGoalLoop.StepStatus.NO_CHANGE, same.status)

        val unexpected = AutonomousGoalLoop.evaluateTransition(before, after, "Payment")
        assertEquals(AutonomousGoalLoop.StepStatus.CHANGED_UNEXPECTED, unexpected.status)

        val empty = AutonomousGoalLoop.evaluateTransition(before, "", "Send")
        assertEquals(AutonomousGoalLoop.StepStatus.EMPTY_TREE, empty.status)
        assertEquals("escalate_ocr_or_screenshot", empty.nextActionHint)
    }

    @Test
    fun harnessExportsPureKotlinJsonAndBaselineDelta() {
        val report = AntiProHarness.run("quick")
        assertTrue(report.allPassed)
        val json = report.toJsonString()
        assertTrue(json.startsWith("{") && json.endsWith("}"))
        assertTrue(json.contains("\"checks\":["))
        val deltaLine = report.summaryLine(baselineMs = report.totalDurationMs + 5L)
        assertTrue("got: $deltaLine", deltaLine.contains("faster"))
    }
}
