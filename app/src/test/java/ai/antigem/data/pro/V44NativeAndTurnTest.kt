package ai.antigem.data.pro

import ai.antigem.data.audio.speech.NeuTtsEngine
import ai.antigem.data.jarvis.TinyAsrTranscriber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V44NativeAndTurnTest {

    @Test
    fun adaptiveEndSilenceIsSnappierForShortCommands() {
        val sr = TinyAsrTranscriber.SAMPLE_RATE_HZ
        assertEquals(420L, TinyAsrTranscriber.effectiveEndSilenceMs(sr / 2))
        assertEquals(420L, TinyAsrTranscriber.effectiveEndSilenceMs(TinyAsrTranscriber.SHORT_UTTERANCE_THRESHOLD_SAMPLES - 1))
        assertEquals(620L, TinyAsrTranscriber.effectiveEndSilenceMs(TinyAsrTranscriber.SHORT_UTTERANCE_THRESHOLD_SAMPLES))
        assertEquals(620L, TinyAsrTranscriber.effectiveEndSilenceMs(sr * 4))
    }

    @Test
    fun codeGraphIndexesSymbolsAndSkipsBuildDir() {
        val root = java.nio.file.Files.createTempDirectory("codegraph_v44_").toFile()
        try {
            val src = File(root, "src").apply { mkdirs() }
            File(src, "Demo.kt").writeText(
                """
                class FastEngine {
                    fun runTurn() {}
                }
                """.trimIndent()
            )
            val buildDir = File(root, "build").apply { mkdirs() }
            File(buildDir, "Generated.kt").writeText("class ShouldBeSkipped {}")

            val snap = CodeGraphIndex.indexDir(root, maxFiles = 50, maxFileBytes = 64_000L)
            assertEquals(1, snap.filesIndexed)
            assertTrue(CodeGraphIndex.query("FastEngine", snapshot = snap).any { it.kind == "class" && it.line == 1 })
            assertTrue(CodeGraphIndex.query("runTurn", snapshot = snap).any { it.kind == "fn" && it.line == 2 })
            assertTrue(CodeGraphIndex.query("ShouldBeSkipped", snapshot = snap).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun splitForFastStartHandlesDevanagariAndLongSentences() {
        val hi = "नमस्ते सर, आज का मौसम बहुत अच्छा है। मैं अभी आपके लिए सारा कोड जांच रहा हूं और तुरंत जवाब दूंगा।"
        val chunks = NeuTtsEngine.splitForFastStart(hi, firstChunkChars = 64, nextChunkChars = 120)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.first().length <= 64)
        assertTrue(chunks.all { it.isNotBlank() })
    }
}
