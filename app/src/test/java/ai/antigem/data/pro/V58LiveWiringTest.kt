package ai.antigem.data.pro

import ai.antigem.data.ipc.ProEventBus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class V58LiveWiringTest {

    private lateinit var tmpDir: File

    @Before
    fun setUp() {
        tmpDir = createTempDirectory("v58_wiring_").toFile()
        SemanticMemoryIndex.clearForTests()
        OfflineActionQueue.clearForTests()
        OfflineActionQueue.init(tmpDir)
        AgentTraceStore.clearForTests()
        AgentTraceStore.init(tmpDir)
    }

    @After
    fun tearDown() {
        SemanticMemoryIndex.clearForTests()
        OfflineActionQueue.clearForTests()
        AgentTraceStore.clearForTests()
        tmpDir.deleteRecursively()
    }

    @Test
    fun replayActionHandlesSemanticTraceAndEventAndRejectsUnknown() {
        // event
        val evAction = OfflineActionQueue.enqueue("event", "sync_complete")
        assertTrue(CheckpointBackgroundWorker.replayAction(evAction))
        val events = ProEventBus.recent(limit = 5, topicPrefix = "offline.replay")
        assertTrue(events.any { it.payload == "sync_complete" })

        // trace
        val trAction = OfflineActionQueue.enqueue("trace", "hello_offline")
        assertTrue(CheckpointBackgroundWorker.replayAction(trAction))
        assertTrue(AgentTraceStore.summarize().count >= 1)

        // semantic
        val semAction = OfflineActionQueue.enqueue("semantic", "note:1|note|Moto G54 5G runs Dimensity 7020")
        assertTrue(CheckpointBackgroundWorker.replayAction(semAction))
        val hits = SemanticMemoryIndex.search("Dimensity 7020", limit = 3)
        assertEquals(1, hits.size)
        assertEquals("note:1", hits[0].id)

        // unknown kind fails cleanly so processBatch can retry/drop
        val unknown = OfflineActionQueue.enqueue("unsupported_kind", "x", maxAttempts = 1)
        assertFalse(CheckpointBackgroundWorker.replayAction(unknown))
    }

    @Test
    fun processBatchWithReplayActionDrainsSucceededAndDropsExhausted() {
        OfflineActionQueue.enqueue("semantic", "fix:42|fix|apt-get exit 100 solved by dpkg configure")
        OfflineActionQueue.enqueue("unknown_kind", "bad", maxAttempts = 1)

        val (ok, fail) = OfflineActionQueue.processBatch(limit = 10, CheckpointBackgroundWorker::replayAction)
        assertEquals(1, ok)
        assertEquals(1, fail)
        assertEquals(0, OfflineActionQueue.pending().size)

        val hits = SemanticMemoryIndex.search("dpkg configure", limit = 3)
        assertTrue(hits.any { it.id == "fix:42" })
    }

    @Test
    fun desktopPreviewMathMapsFitCoordinatesAndRejectsLetterbox() {
        // 1280x1024 (5:4) inside 200x100 (2:1) box -> drawnW=125, drawnH=100, padX=37.5, padY=0
        assertEquals(null, DesktopPreviewMath.mapFitTapToX11(10f, 50f, 200f, 100f, 1280, 1024))
        assertEquals(null, DesktopPreviewMath.mapFitTapToX11(190f, 50f, 200f, 100f, 1280, 1024))
        val center = DesktopPreviewMath.mapFitTapToX11(100f, 50f, 200f, 100f, 1280, 1024)
        assertEquals(DesktopPreviewMath.X11Point(640, 512), center)
        val topLeft = DesktopPreviewMath.mapFitTapToX11(37.5f, 0f, 200f, 100f, 1280, 1024)
        assertEquals(DesktopPreviewMath.X11Point(0, 0), topLeft)
        assertEquals(null, DesktopPreviewMath.mapFitTapToX11(10f, 10f, 0f, 100f, 1280, 1024))
        assertEquals(2, DesktopPreviewMath.computeInSampleSize(1280, 1024, maxDim = 960))
        assertEquals(1, DesktopPreviewMath.computeInSampleSize(800, 600, maxDim = 960))
    }

    @Test
    fun desktopMcpHelperChecksTmpdirAndTermuxPackagesAndGiRequireVersion() {
        val script = DesktopMcpHelper.buildServerScript("/tmp/test.sock")
        assertTrue(script.contains("x11_socket_candidates"))
        assertTrue(script.contains("ai.antipro"))
        assertTrue(script.contains("hasattr(gi, \"require_version\")"))
        assertTrue(script.contains("termux-x11-nightly xdotool scrot at-spi2-core dbus xfce4"))
        assertTrue(script.contains("has_atspi_bus"))
        assertTrue(script.contains("Atspi.get_desktop(0)"))
        assertTrue(script.contains("s.connect(p)"))
        assertTrue(script.contains("at-spi-bus-launcher (accessibility bus not running)"))
        assertTrue(script.contains("worker_code"))
        assertFalse(script.contains("PREVIEW_PATH = os.environ.get(\"ANTIPRO_DESKTOP_PREVIEW\", \"/tmp/antipro-desktop-preview.png\")"))
    }

    @Test
    fun voiceEngineRouterDetectsAgentsModelsLayout() {
        val models = File(tmpDir, ".agents/models").apply { mkdirs() }
        val tiny = File(models, "tinyasr").apply { mkdirs() }
        File(models, "silero_vad.onnx").writeText("vad")
        File(tiny, "en-es-it-pt.tzf").writeText("stt")

        val st = ai.antigem.data.jarvis.VoiceEngineRouter.status(tmpDir)
        assertTrue(st.offlinePackReady)
        assertEquals(ai.antigem.data.jarvis.VoiceEngineRouter.Tier.TIER_B_OFFLINE_ONNX, st.activeTier)
        assertEquals(models.absolutePath, st.modelsDir)
    }

    @Test
    fun agentTraceStoreReloadsPersistedJsonlOnInit() {
        AgentTraceStore.record(name = "jarvis.tool.ok_op", provider = "jarvis", toolMs = 12L, totalMs = 12L, ok = true)
        AgentTraceStore.record(name = "jarvis.tool.fail_op", provider = "jarvis", toolMs = 4L, totalMs = 4L, ok = false)
        AgentTraceStore.clearForTests()
        assertEquals(0, AgentTraceStore.summarize().count)

        AgentTraceStore.init(tmpDir)
        val s = AgentTraceStore.summarize()
        assertEquals(2, s.count)
        assertEquals(1, s.errorCount)
    }

    @Test
    fun desktopPreviewStateAndAudioBridgeSupport() {
        DesktopPreviewState.reset()
        DesktopPreviewState.update(active = true, lastAction = "live :0", display = ":0", autoShow = true)
        DesktopPreviewState.setFullscreen(true)
        assertTrue(DesktopPreviewState.state.value.fullscreen)
        assertTrue(DesktopPreviewState.state.value.visible)
        DesktopPreviewState.toggleSmooth()
        assertFalse(DesktopPreviewState.state.value.smoothMode)
        DesktopPreviewState.setAudioEnabled(true)
        assertTrue(DesktopPreviewState.state.value.audioEnabled)
        DesktopPreviewState.setFps(12)
        assertEquals(12, DesktopPreviewState.state.value.fps)
        DesktopPreviewState.setVisible(false)
        assertFalse(DesktopPreviewState.state.value.fullscreen)

        val script = DesktopMcpHelper.buildServerScript("/tmp/test.sock")
        assertTrue(script.contains("PULSE_SERVER"))
        assertTrue(script.contains("ensure_audio"))
        assertTrue(script.contains("has_pulseaudio"))
        DesktopPreviewState.reset()
    }

    @Test
    fun codeModeSdkAndDeferredCatalogFilter() {
        val sdkFile = CodeModeSdkHelper.ensureInstalled(tmpDir, "/tmp/antipro.sock")
        assertTrue(sdkFile.isFile)
        assertTrue(CodeModeSdkHelper.defaultSkillFile(tmpDir).isFile)
        val sdk = sdkFile.readText()
        for (cmd in listOf("mcp_catalog", "mcp_describe", "web_search", "blood_fetch", "code_graph_query", "memory_recovery", "recent", "desktop_preview_update", "guard_profile", "guard_audit", "guard_eval", "redact")) {
            assertTrue("Missing command $cmd", sdk.contains("\"$cmd\""))
        }

        val filtered = DeferredMcpCatalog.compactIndex("guard")
        assertTrue(filtered.contains("guard_eval"))
        assertTrue(filtered.contains("guard_audit"))
        assertTrue(filtered.contains("guard_profile"))
        assertFalse(filtered.contains("blood_fetch"))
    }

    @Test
    fun bloodMotionHelperRegistersGlobalMcpAndSkill() {
        val script = BloodMotionHelper.ensureInstalled(tmpDir, "/tmp/antipro.sock")
        assertTrue(script.isFile)
        assertTrue(BloodMotionHelper.defaultConfigFile(tmpDir).isFile)
        assertTrue(BloodMotionHelper.defaultSkillFile(tmpDir).isFile)
        val py = script.readText()
        assertTrue(py.contains("bloodmotion_status"))
        assertTrue(py.contains("bloodmotion_install"))
        assertTrue(py.contains("bloodmotion_check"))
        assertTrue(py.contains("bloodmotion_render"))
        assertTrue(py.contains("SHA256SUMS"))
        assertTrue(py.contains("ld-linux-aarch64.so.1"))

        val filtered = DeferredMcpCatalog.compactIndex("bloodmotion")
        assertTrue(filtered.contains("bloodmotion_render"))
        assertTrue(filtered.contains("bloodmotion_status"))
    }
}
