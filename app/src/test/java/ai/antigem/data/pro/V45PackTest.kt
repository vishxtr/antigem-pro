package ai.antigem.data.pro

import ai.antigem.data.voice.FullDuplexBargeInMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V45PackTest {

    @Test
    fun bargeInEchoBoostRejectsBorderlineEchoRightAfterGuardWindow() {
        val d = FullDuplexBargeInMonitor.BargeInDetector(
            thresholdRms = 1000.0,
            requiredSpeechFrames = 2,
            echoGuardMs = 300L,
            echoBoostMs = 1000L,
            echoBoostMultiplier = 1.4
        )
        d.reset(0L)
        // Right after echoGuard (t=320..360ms), threshold is ~1400 -> 1200 RMS should NOT trigger
        assertFalse(d.onFrame(1200.0, 320L))
        assertFalse(d.onFrame(1200.0, 340L))
        // After echoBoost expires (t=1400..1420ms), threshold is back to 1000 -> 1200 RMS SHOULD trigger
        assertFalse(d.onFrame(1200.0, 1400L))
        assertTrue(d.onFrame(1200.0, 1420L))
    }

    @Test
    fun codeGraphCacheRoundTripsAndRespectsExpiry() {
        val dir = java.nio.file.Files.createTempDirectory("cg_cache_v45_").toFile()
        try {
            val cache = File(dir, "graph.tsv")
            val snap = CodeGraphIndex.Snapshot(
                rootPath = dir.absolutePath,
                filesIndexed = 3,
                symbols = mapOf(
                    "fastengine" to listOf(
                        CodeGraphIndex.SymbolHit("FastEngine", "class", "src/FastEngine.kt", 12)
                    )
                ),
                builtAtMs = 10_000L
            )
            assertTrue(CodeGraphIndex.saveCache(cache, snap))
            val loaded = CodeGraphIndex.loadCache(cache, maxAgeMs = 5_000L, nowMs = 12_000L)
            assertNotNull(loaded)
            assertEquals(3, loaded!!.filesIndexed)
            assertTrue(CodeGraphIndex.query("FastEngine", snapshot = loaded).any { it.line == 12 })

            val expired = CodeGraphIndex.loadCache(cache, maxAgeMs = 5_000L, nowMs = 20_000L)
            assertNull(expired)
        } finally {
            dir.deleteRecursively()
        }
    }
}
