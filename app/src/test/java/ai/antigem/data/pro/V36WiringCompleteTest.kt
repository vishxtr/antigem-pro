package ai.antigem.data.pro

import ai.antigem.data.audio.speech.NeuTtsEngine
import ai.antigem.data.jarvis.TinyAsrTranscriber
import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class V36WiringCompleteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun tinyAsrTranscriberConvertsPcmAndComputesRmsSafely() {
        val src = shortArrayOf(0, 16384, -16384, 32767, -32768)
        val dst = FloatArray(src.size)
        TinyAsrTranscriber.pcm16ToFloat(src, src.size, dst)
        assertEquals(0f, dst[0], 0.0001f)
        assertEquals(0.5f, dst[1], 0.001f)
        assertEquals(-0.5f, dst[2], 0.001f)
        assertTrue(dst[3] in 0.99f..1.0f)
        assertEquals(-1.0f, dst[4], 0.0001f)

        assertEquals(0f, TinyAsrTranscriber.computeRms(floatArrayOf()), 0.0001f)
        assertEquals(0f, TinyAsrTranscriber.computeRms(floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY)), 0.0001f)
        assertEquals(0.5f, TinyAsrTranscriber.computeRms(floatArrayOf(0.5f, -0.5f, 0.5f, -0.5f)), 0.001f)
    }

    @Test
    fun handoffPacketIncludesDeferredMcpCatalog() {
        val pkt = HandoffPacketBuilder.build(
            HandoffPacketBuilder.HandoffInput(
                sourceAgent = AgentKind.OPENCODE,
                targetAgent = AgentKind.CLAUDE,
                sourceChatId = "chat-123",
                reason = "quota",
                originalGoal = "Finish TinyASR wiring"
            )
        )
        assertTrue(pkt.text.contains("code_graph_query"))
        assertTrue(pkt.text.contains("tinyasr_status"))
        assertTrue(pkt.text.contains("web_search"))
    }

    @Test
    fun compactToolDispatcherHandlesUvThermalAndMcpActions() {
        val (uvOk, uvOut) = CompactToolDispatcher.dispatchLocal("uv_rewrite", "pip install requests")
        assertTrue(uvOk)
        assertEquals("uv pip install requests", uvOut)

        val (thOk, thOut) = CompactToolDispatcher.dispatchLocal("thermal_status")
        assertTrue(thOk)
        assertTrue(thOut.contains("thr"))

        val (mcpOk, mcpOut) = CompactToolDispatcher.dispatchLocal("mcp_catalog")
        assertTrue(mcpOk)
        assertTrue(mcpOut.contains("memory_recovery"))
    }

    @Test
    fun neuTtsStatusRespectsThermalGovernor() {
        val home = tmp.newFolder("neutts-home")
        try {
            ThermalGovernor.setStatusForTest(3)
            val hot = NeuTtsEngine.status(home)
            assertEquals(1, hot.recommendedThreads)
        } finally {
            ThermalGovernor.setStatusForTest(0)
        }
        val cool = NeuTtsEngine.status(home)
        assertEquals(LocalModelRegistry.recommendedMobileThreads(Runtime.getRuntime().availableProcessors()), cool.recommendedThreads)
    }
}
