package ai.antigem.data.pro

import ai.antigem.data.voice.FullDuplexBargeInMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V18GapFreeTest {

    @Test
    fun toolOutputTrimmerStatsFlowUpdatesReactively() {
        ToolOutputTrimmer.resetSavingsStats()
        assertEquals(0L, ToolOutputTrimmer.stats.value.commandsCompressed)
        assertEquals(0L, ToolOutputTrimmer.stats.value.savedBytes)

        val raw = buildString {
            appendLine("> Task :app:preBuild UP-TO-DATE")
            repeat(15) { appendLine("Downloading https://example.com/lib-$it.jar") }
            appendLine("e: Boom.kt:1 Error")
        }
        ToolOutputTrimmer.compressCommandOutput("./gradlew build", raw, 2000)

        assertEquals(1L, ToolOutputTrimmer.stats.value.commandsCompressed)
        assertTrue(ToolOutputTrimmer.stats.value.savedBytes > 0L)
        assertTrue(ToolOutputTrimmer.stats.value.estimatedTokensSaved > 0L)
    }

    @Test
    fun turnEndDetectorExtendsSilenceForHinglishMidThought() {
        val det = FullDuplexBargeInMonitor.TurnEndDetector(baseSilenceMs = 650L, incompleteSilenceMs = 1_350L)
        assertEquals(650L, det.requiredSilenceMs("open chrome"))
        assertEquals(1_350L, det.requiredSilenceMs("open chrome aur"))
        assertEquals(1_350L, det.requiredSilenceMs("build fail hua kyunki"))
    }
}
