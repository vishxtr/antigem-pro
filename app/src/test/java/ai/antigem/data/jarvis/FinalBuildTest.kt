package ai.antigem.data.jarvis

import ai.antigem.data.pro.WorktreeManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class FinalBuildTest {

    private lateinit var tempHome: File

    @Before
    fun setUp() {
        tempHome = createTempDirectory("antipro_final_").toFile()
        VoiceLexiconFixer.clearForTests()
    }

    @Test
    fun voiceLexiconFixesCommonCodingMishearsAndCustomRules() {
        VoiceLexiconFixer.init(tempHome)
        val fixed = VoiceLexiconFixer.fix("Switch anti gravity to open code and run get status for the a p k")
        assertEquals("Switch Antigravity to opencode and run git status for the APK", fixed)

        VoiceLexiconFixer.addRule("my repo", "AntiGem Pro")
        assertEquals("Build AntiGem Pro", VoiceLexiconFixer.fix("Build my repo"))
    }

    @Test
    fun voiceEngineRouterFallsBackSafelyToTierC() {
        assertEquals(
            VoiceEngineRouter.Tier.TIER_C_ANDROID_SILENT,
            VoiceEngineRouter.selectTier(tempHome, cloudKeyConfigured = false)
        )
        assertFalse(VoiceEngineRouter.isOfflinePackReady(tempHome))

        val models = VoiceEngineRouter.modelsDir(tempHome).apply { mkdirs() }
        File(models, "silero_vad.onnx").writeText("vad")
        File(models, "encoder.onnx").writeText("stt")
        assertTrue(VoiceEngineRouter.isOfflinePackReady(tempHome))
        assertEquals(
            VoiceEngineRouter.Tier.TIER_B_OFFLINE_ONNX,
            VoiceEngineRouter.selectTier(tempHome, cloudKeyConfigured = false)
        )
        assertEquals(
            VoiceEngineRouter.Tier.TIER_A_CLOUD_LIVE,
            VoiceEngineRouter.selectTier(tempHome, cloudKeyConfigured = true)
        )
    }

    @Test
    fun worktreeSanitizesNamesSafely() {
        assertEquals("fix_auth_flow", WorktreeManager.sanitizeName("Fix Auth Flow!"))
    }

    @Test
    fun benchmarkRunsCleanly() {
        val res = ai.antigem.data.pro.AntiproBenchmark.run(iterations = 10)
        assertEquals(10, res.iterations)
        assertTrue(res.formatSummary().contains("UI Diff"))
    }
}
