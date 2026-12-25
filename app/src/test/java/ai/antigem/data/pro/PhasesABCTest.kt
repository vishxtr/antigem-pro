package ai.antigem.data.pro

import ai.antigem.data.automation.AndroidIntentShortcuts
import ai.antigem.data.automation.UiMacroStore
import ai.antigem.data.automation.WatchRuleStore
import ai.antigem.data.ipc.ProEventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class PhasesABCTest {

    private lateinit var tempHome: File

    @Before
    fun setUp() {
        tempHome = createTempDirectory("antipro_abc_").toFile()
        SharedMemoryStore.clearForTests()
        UiMacroStore.clearForTests()
        WatchRuleStore.clearForTests()
        ProEventBus.clearForTests()
    }

    @Test
    fun gitHubConfigSyncScrubsSecretsAndExportsBundle() {
        SharedMemoryStore.init(tempHome)
        UiMacroStore.init(tempHome)
        SharedMemoryStore.setRules("Use dark mode.\napi_key=super_secret_token_12345")
        SharedMemoryStore.put("gh_note", "token=ghp_abcdefghijklmnopqrstuvwxyz1234", pinned = true)
        UiMacroStore.saveRawJson("open_home", "go home", "com.android.launcher", "[]")

        val res = GitHubConfigSync.exportBundle(tempHome)
        assertTrue(res.ok)
        assertEquals(5, res.filesWritten)
        assertTrue(res.scrubbedCount >= 2)

        val rulesText = File(GitHubConfigSync.backupDir(tempHome), "RULES.md").readText()
        assertFalse(rulesText.contains("super_secret_token_12345"))
        assertTrue(rulesText.contains("[REDACTED_SECRET]"))

        val status = GitHubConfigSync.statusSummary(tempHome)
        assertTrue(status.contains("manifest.json"))
    }

    @Test
    fun watchRulesMatchEmitEventAndTrackHits() {
        WatchRuleStore.add("dl_done", "100%", packageFilter = "browser", emitTopic = "download.done")
        val noHit = WatchRuleStore.evaluate("com.example.other", "100% done")
        assertTrue(noHit.isEmpty())

        val hit = WatchRuleStore.evaluate("com.example.browser", "File download 100% complete")
        assertEquals(1, hit.size)
        assertEquals(1, WatchRuleStore.list().first().hits)
        assertEquals("download.done", ProEventBus.recent(5, "download.").first().topic)
    }

    @Test
    fun repoOutlineMapperExtractsSymbolsAndLines() {
        val src = File(tempHome, "Sample.kt")
        src.writeText(
            """
            package demo
            class SampleService {
                fun runTask() {}
            }
            """.trimIndent()
        )
        val out = RepoOutlineMapper.mapRepo(tempHome)
        assertTrue(out.contains("Sample.kt"))
        assertTrue(out.contains("L2: class SampleService"))
        assertTrue(out.contains("L3: fun runTask"))
    }

    @Test
    fun workflowRunnerDiscoversBuiltInsAndHandlesUnknown() {
        assertNotNull(WorkflowRunner.find("media_shorts_9x16"))
        assertNotNull(WorkflowRunner.find("ffmpeg_check"))
        val (code, msg) = WorkflowRunner.runWorkflow("does_not_exist", tempHome)
        assertEquals(-1, code)
        assertTrue(msg.contains("Unknown workflow"))
    }

    @Test
    fun intentShortcutsExposeSupportedKeys() {
        assertTrue(AndroidIntentShortcuts.supported.contains("wifi"))
        assertTrue(AndroidIntentShortcuts.supported.contains("developer"))
    }
}
