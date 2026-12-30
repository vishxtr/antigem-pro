package ai.antigem.data.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class V36SpeedContextTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun codeGraphIndexesAndQueriesExactSymbolLocations() {
        val root = tmp.newFolder("repo")
        val src = File(root, "src").apply { mkdirs() }
        File(src, "Billing.kt").writeText(
            """
            package demo
            class TaxCalculator {
                fun calculateGst(amount: Double): Double = amount * 0.18
            }
            """.trimIndent()
        )
        // build/ directory must be skipped
        val buildDir = File(root, "build").apply { mkdirs() }
        File(buildDir, "Generated.kt").writeText("fun calculateGst() {}")

        val snap = CodeGraphIndex.indexDir(root)
        assertEquals(1, snap.filesIndexed)

        val hits = CodeGraphIndex.query("calculateGst", snapshot = snap)
        assertEquals(1, hits.size)
        assertEquals("fn", hits[0].kind)
        assertTrue(hits[0].file.endsWith("Billing.kt"))
        assertEquals(3, hits[0].line)

        val classHits = CodeGraphIndex.query("tax", snapshot = snap)
        assertEquals(1, classHits.size)
        assertEquals("TaxCalculator", classHits[0].symbol)
    }

    @Test
    fun uvEnvHelperRewritesPipInstallSafely() {
        assertEquals("uv pip install httpx", UvEnvHelper.rewritePipCommand("pip install httpx", true))
        assertEquals("uv pip install numpy", UvEnvHelper.rewritePipCommand("pip3 install numpy", true))
        assertEquals("uv pip install rich", UvEnvHelper.rewritePipCommand("python3 -m pip install rich", true))
        assertEquals("uv pip list", UvEnvHelper.rewritePipCommand("uv pip list", true))
        assertEquals("pip install httpx", UvEnvHelper.rewritePipCommand("pip install httpx", false))
        assertEquals("pip freeze", UvEnvHelper.rewritePipCommand("pip freeze", true))

        val home = tmp.newFolder("uvhome")
        assertFalse(UvEnvHelper.isInstalled(home))
    }

    @Test
    fun memoryBloatMonitorClassifiesLevelsAndPrioritizesPinnedDecisions() {
        val empty = MemoryBloatMonitor.inspect("", emptyList())
        assertEquals(MemoryBloatMonitor.Level.OK, empty.level)

        val items = listOf(
            SharedMemoryStore.MemoryItem("1", "old", "a".repeat(200), "global", pinned = false, updatedAt = 1L),
            SharedMemoryStore.MemoryItem("2", "arch", "Use Kotlin + Rust 16KB", "global", pinned = true, updatedAt = 2L)
        )
        val ok = MemoryBloatMonitor.inspect("Keep it fast", items)
        assertEquals(MemoryBloatMonitor.Level.OK, ok.level)
        assertEquals(1, ok.pinnedCount)

        val bloated = MemoryBloatMonitor.inspect("x".repeat(13_000), items)
        assertEquals(MemoryBloatMonitor.Level.BLOATED, bloated.level)

        val packet = MemoryBloatMonitor.buildRecoveryPacket("Rule: no beep", items, maxChars = 500)
        assertTrue(packet.contains("Compaction Recovery"))
        assertTrue(packet.contains("[PIN] arch"))
        assertTrue(packet.indexOf("[PIN] arch") < packet.indexOf("old"))
    }
}
