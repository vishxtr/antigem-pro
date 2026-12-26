package ai.antigem.data.pro

import ai.antigem.data.voice.FullDuplexBargeInMonitor
import ai.antigem.domain.model.AgentKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.math.sin

class V13CoreUpgradeTest {

    private lateinit var tempHome: File

    @Before
    fun setup() {
        tempHome = kotlin.io.path.createTempDirectory("antipro-v13-test").toFile()
        ToolOutputTrimmer.resetSavingsStats()
        QuotaWatcher.clearForTests()
        QuotaFailoverCoordinator.clearForTests()
        SharedMemoryStore.clearForTests()
        SharedMemoryStore.init(tempHome)
        TurnCheckpointStore.init(tempHome)
    }

    @After
    fun tearDown() {
        SharedMemoryStore.clearForTests()
        QuotaWatcher.clearForTests()
        QuotaFailoverCoordinator.clearForTests()
        tempHome.deleteRecursively()
    }

    @Test
    fun rtkCompressCommandOutputSavesTokensAndPreservesErrors() {
        val raw = buildString {
            appendLine("> Task :app:preBuild UP-TO-DATE")
            appendLine("> Task :app:compileDebugKotlin")
            repeat(20) { appendLine("Downloading https://repo.example/dep-$it.jar") }
            appendLine("e: MainActivity.kt:18 Unresolved reference boom")
            appendLine("BUILD FAILED in 6s")
        }
        val compressed = ToolOutputTrimmer.compressCommandOutput("./gradlew assembleDebug", raw, 4000)
        assertTrue(compressed.contains("Unresolved reference boom"))
        assertTrue(compressed.contains("BUILD FAILED"))
        assertFalse(compressed.contains("Downloading"))
        assertTrue(compressed.length < raw.length)
        assertTrue(ToolOutputTrimmer.totalSavedBytes() > 0L)
        assertEquals(1L, ToolOutputTrimmer.commandsCompressed())
        assertTrue(ToolOutputTrimmer.estimatedTokensSaved() > 0L)
    }

    @Test
    fun rtkCollapsesGrepAndGitStatusNoise() {
        val grepRaw = (1..10).joinToString("\n") { "src/App.kt:$it: val item$it = $it" }
        val grepOut = ToolOutputTrimmer.compressCommandOutput("rg item", grepRaw, 2000)
        assertTrue(grepOut.contains("src/App.kt:1:"))
        assertTrue(grepOut.contains("src/App.kt:4:"))
        assertFalse(grepOut.contains("src/App.kt:9:"))
        assertTrue(grepOut.contains("collapsed"))

        val statusRaw = "On branch main\nYour branch is up to date.\n(use \"git add <file>...\" to stage)\n\tmodified:   Foo.kt\n"
        val statusOut = ToolOutputTrimmer.compressCommandOutput("git status", statusRaw, 1000)
        assertTrue(statusOut.contains("modified:   Foo.kt"))
        assertFalse(statusOut.contains("use \"git add"))
    }

    @Test
    fun adaptiveBargeInRejectsSteadyNoiseAndHighFrequencyHiss() {
        val det = FullDuplexBargeInMonitor.BargeInDetector(
            thresholdRms = 1000.0,
            requiredSpeechFrames = 4,
            echoGuardMs = 200L,
            noiseFloorMultiplier = 2.5
        )
        det.reset(0L)
        // Feed 10 steady ambient noise frames around 800 RMS so dynamic threshold rises to ~2000
        for (i in 1..10) {
            assertFalse(det.onFrame(800.0, 200L + i * 20L, zcr = 0.12))
        }
        assertTrue(det.currentNoiseFloorRms() > 700.0)

        // Loud high-frequency hiss (ZCR 0.70 outside speech band) must NOT trigger barge-in
        for (i in 11..20) {
            assertFalse(det.onFrame(3000.0, 200L + i * 20L, zcr = 0.70))
        }

        // Loud signal inside speech band (ZCR 0.14) above adaptive threshold triggers on 4th frame
        assertFalse(det.onFrame(2600.0, 700L, zcr = 0.14))
        assertFalse(det.onFrame(2600.0, 720L, zcr = 0.14))
        assertFalse(det.onFrame(2600.0, 740L, zcr = 0.14))
        assertTrue(det.onFrame(2600.0, 760L, zcr = 0.14))
        // Single-fire per speaking turn
        assertFalse(det.onFrame(2600.0, 780L, zcr = 0.14))
    }

    @Test
    fun computeZcrAndTurnEndDetectorBehaveAccurately() {
        val sine = ShortArray(320) { i -> (sin(2.0 * Math.PI * 500.0 * i / 16000.0) * 8000).toInt().toShort() }
        val zcr = FullDuplexBargeInMonitor.computeZcr(sine, sine.size)
        // 500 Hz @ 16 kHz -> ~0.0625 zero crossings per sample (right inside speech band)
        assertTrue("Expected speech-band ZCR, got $zcr", zcr in 0.04..0.10)

        val turnEnd = FullDuplexBargeInMonitor.TurnEndDetector(baseSilenceMs = 600L, incompleteSilenceMs = 1300L)
        assertTrue(turnEnd.shouldFinalize("open youtube", 650L))
        assertFalse(turnEnd.shouldFinalize("open youtube and", 650L))
        assertTrue(turnEnd.shouldFinalize("open youtube and", 1350L))
        assertFalse(turnEnd.shouldFinalize("kal meeting hai aur", 700L))
    }

    @Test
    fun quotaFailoverCheckpointsAndRoutesToNextHealthyAgent() {
        assertNull(QuotaFailoverCoordinator.evaluateError("c1", AgentKind.AGY, "network timeout"))

        val plan = QuotaFailoverCoordinator.evaluateError(
            chatId = "c1",
            currentAgent = AgentKind.AGY,
            errorText = "HTTP 429 RESOURCE_EXHAUSTED quota exceeded",
            summaryHint = "Working on RTK compressor",
            nowMs = 10_000L
        )
        assertNotNull(plan)
        assertEquals(AgentKind.AGY, plan!!.fromAgent)
        assertEquals(AgentKind.OPENCODE, plan.toAgent)
        assertFalse(QuotaWatcher.isAvailable(AgentKind.AGY, nowMs = 10_000L))

        val saved = TurnCheckpointStore.load("c1")
        assertNotNull(saved)
        assertTrue(saved!!.summary.contains("RTK compressor"))
    }

    @Test
    fun topKMemoryRetrievalKeepsPromptBoundedAndRelevant() {
        SharedMemoryStore.put("cert_pin", "Keystore SHA-256 2cb5dbe0", pinned = true)
        repeat(20) { i ->
            SharedMemoryStore.put("noise_$i", "Random unrelated UI color preference item $i")
        }
        SharedMemoryStore.put("rtk_note", "Rust Token Killer compresses gradle and git output")

        val snippet = SharedMemoryStore.buildRelevantContextSnippet(
            query = "gradle rtk token",
            maxChars = 1200,
            topK = 3
        )
        assertTrue(snippet.contains("cert_pin"))
        assertTrue(snippet.contains("rtk_note"))
        assertFalse(snippet.contains("noise_19"))
    }
}
