package ai.antigem.data.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

class V47MasterTest {

    @Before
    fun setUp() {
        HardwareControlStore.clearForTests()
        AppSkillCardStore.clearForTests()
    }

    @org.junit.After
    fun tearDown() {
        HardwareControlStore.clearForTests()
        AppSkillCardStore.clearForTests()
    }

    @Test
    fun hardwareControlsClampAndRespectSelfTuneLock() {
        assertTrue(HardwareControlStore.setKey("mic_gain", "9.9", fromAgent = true).isSuccess)
        assertEquals(4.0f, HardwareControlStore.current().micGain, 1e-4f)

        // Lock self-tuning as user; agent must be blocked from changing controls or unlocking itself
        assertTrue(HardwareControlStore.setKey("self_tune_allowed", "false", fromAgent = false).isSuccess)
        assertTrue(HardwareControlStore.setKey("mic_gain", "1.5", fromAgent = true).isFailure)
        assertTrue(HardwareControlStore.setKey("self_tune_allowed", "true", fromAgent = true).isFailure)
        assertTrue(HardwareControlStore.autoCalibrate(0.005f, fromAgent = true).isFailure)

        // User can still change controls directly
        assertTrue(HardwareControlStore.applyProfile(HardwareControlStore.PerfProfile.TURBO, fromAgent = false).isSuccess)
        assertEquals(340L, HardwareControlStore.current().shortTurnSilenceMs)
    }

    @Test
    fun hardwareAutoCalibrateAdaptsToRoomNoise() {
        assertTrue(HardwareControlStore.autoCalibrate(0.004f, fromAgent = false).isSuccess)
        val quietGain = HardwareControlStore.current().micGain
        assertTrue(HardwareControlStore.autoCalibrate(0.025f, fromAgent = false).isSuccess)
        val noisyGain = HardwareControlStore.current().micGain
        assertTrue("Quiet room should have higher gain than noisy room", quietGain > noisyGain)
    }

    @Test
    fun appSkillCardStorePersistsAndFindsBuiltins() {
        val dir = Files.createTempDirectory("skills_v47_").toFile()
        try {
            AppSkillCardStore.init(dir)
            assertNotNull(AppSkillCardStore.get("whatsapp"))
            AppSkillCardStore.save("zomato", "com.application.zomato", "Zomato", "Use search tab directly")
            AppSkillCardStore.init(dir) // reload from disk
            val reloaded = AppSkillCardStore.get("com.application.zomato")
            assertNotNull(reloaded)
            assertEquals("Zomato", reloaded!!.title)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun universalHarnessPassesEverySubsystemCheck() {
        val report = AntiProHarness.run("quick")
        assertTrue("Expected all harness checks to pass: ${report.summaryLine()} / ${report.checks.filter { !it.passed }}", report.allPassed)
        assertTrue(report.totalCount >= 10)
        assertEquals(report.totalCount, report.passedCount)
        assertFalse(report.summaryLine().isBlank())
    }
}
