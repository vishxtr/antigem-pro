package ai.antigem.data.pro

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TinyAsrAndPerfV35Test {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun localModelRegistryContainsVerifiedTinyAsrSpecs() {
        val ids = LocalModelRegistry.SPECS.associateBy { it.id }
        val en = requireNotNull(ids["tinyasr_en"])
        val hi = requireNotNull(ids["tinyasr_hi"])
        val lid = requireNotNull(ids["tinylid"])

        assertTrue(en.isGzip && !en.isGated)
        assertTrue(hi.isGzip && !hi.isGated)
        assertTrue(lid.isGzip && !lid.isGated)
        assertTrue(OptionalAssetDownloader.isSafeDownloadUrl(en.downloadUrl))
        assertTrue(OptionalAssetDownloader.isSafeDownloadUrl(hi.downloadUrl))
        assertTrue(OptionalAssetDownloader.isSafeDownloadUrl(lid.downloadUrl))

        val home = tmp.newFolder("home")
        LocalModelRegistry.ensureDirectories(home)
        assertTrue(File(home, ".agents/models/tinyasr").isDirectory)
    }

    @Test
    fun tinyAsrResolvesModesAndFallsBackForHinglishOrMissingPacks() {
        val both = TinyAsrEngine.Status(
            enReady = true, hiReady = true, lidReady = true, jniReady = true,
            mode = TinyAsrEngine.Mode.AUTO_FALLBACK, recommendedThreads = 2
        )
        assertEquals(TinyAsrEngine.Mode.TINY_HI, TinyAsrEngine.resolveBackend(both, "hi-IN"))
        assertEquals(TinyAsrEngine.Mode.TINY_EN, TinyAsrEngine.resolveBackend(both, "en-IN"))
        assertEquals(TinyAsrEngine.Mode.ANDROID, TinyAsrEngine.resolveBackend(both, ""))
        assertEquals(TinyAsrEngine.Mode.ANDROID, TinyAsrEngine.resolveBackend(both, "hinglish"))

        val noJni = both.copy(jniReady = false, mode = TinyAsrEngine.Mode.TINY_HI)
        assertEquals(TinyAsrEngine.Mode.ANDROID, TinyAsrEngine.resolveBackend(noJni, "hi-IN"))

        val noHi = both.copy(hiReady = false, mode = TinyAsrEngine.Mode.TINY_HI)
        assertEquals(TinyAsrEngine.Mode.ANDROID, TinyAsrEngine.resolveBackend(noHi, "hi-IN"))

        val explicitEn = both.copy(mode = TinyAsrEngine.Mode.TINY_EN)
        assertEquals(TinyAsrEngine.Mode.TINY_EN, TinyAsrEngine.resolveBackend(explicitEn, "hi-IN"))
    }

    @Test
    fun tinyAsrSanitizesPcmAndBlocksPathTraversal() {
        val clean = TinyAsrEngine.sanitizePcm(floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, -2.5f, 0.5f, 3.0f, Float.NEGATIVE_INFINITY))
        assertEquals(0f, clean[0], 0.0001f)
        assertEquals(0f, clean[1], 0.0001f)
        assertEquals(-1f, clean[2], 0.0001f)
        assertEquals(0.5f, clean[3], 0.0001f)
        assertEquals(1f, clean[4], 0.0001f)
        assertEquals(0f, clean[5], 0.0001f)

        val base = tmp.newFolder("tinyasr")
        val inside = File(base, "en-es-it-pt.tzf")
        val outside = File(base.parentFile, "evil.tzf")
        assertTrue(TinyAsrEngine.isPathInsideDir(inside, base))
        assertFalse(TinyAsrEngine.isPathInsideDir(outside, base))
    }

    @Test
    fun thermalGovernorScalesThreadsAndAnimations() {
        assertEquals(2, ThermalGovernor.recommendedThreads(cpuCores = 8, thermalStatus = 0))
        assertEquals(2, ThermalGovernor.recommendedThreads(cpuCores = 8, thermalStatus = 1))
        assertEquals(1, ThermalGovernor.recommendedThreads(cpuCores = 8, thermalStatus = 2))
        assertEquals(1, ThermalGovernor.recommendedThreads(cpuCores = 8, thermalStatus = 4))
        assertFalse(ThermalGovernor.shouldPauseDecorativeAnimations(1))
        assertTrue(ThermalGovernor.shouldPauseDecorativeAnimations(2))
        assertFalse(ThermalGovernor.shouldDeferBackgroundWork(2))
        assertTrue(ThermalGovernor.shouldDeferBackgroundWork(3))
    }

    @Test
    fun resultTtlCacheHandlesExpiryEvictionAndValidation() {
        var now = 1_000L
        val cache = ResultTtlCache(maxEntries = 2, defaultTtlMs = 500L, maxValueChars = 10, clockMs = { now })

        assertFalse(cache.put("web", "", "abc"))
        assertFalse(cache.put("web", "q", ""))
        assertFalse(cache.put("web", "q", "12345678901"))
        assertFalse(cache.put("web", "q", "ok", ttlMs = 0L))

        assertTrue(cache.put("web", "kotlin", "docs1"))
        assertEquals("docs1", cache.get("web", "kotlin"))
        assertEquals(1L, cache.hitCount())

        now = 1_500L
        assertNull(cache.get("web", "kotlin"))
        assertEquals(1L, cache.missCount())

        assertTrue(cache.put("web", "a", "1"))
        assertTrue(cache.put("web", "b", "2"))
        assertTrue(cache.put("web", "c", "3"))
        assertEquals(2, cache.size())
        assertNull(cache.get("web", "a"))
        assertEquals("2", cache.get("web", "b"))
        assertEquals("3", cache.get("web", "c"))
    }

    @Test
    fun deferredMcpCatalogSavesTokensAndResolvesSchemas() {
        val index = DeferredMcpCatalog.compactIndex()
        assertTrue(index.contains("web_search"))
        assertTrue(index.contains("tinyasr_status"))
        assertNotNull(DeferredMcpCatalog.describeTool("WEB_SEARCH"))
        assertNull(DeferredMcpCatalog.describeTool("nonexistent_tool"))
        assertTrue(DeferredMcpCatalog.estimatedTokensSavedPerTurn() > 0)
    }

    @Test
    fun streamCoalescerGateThrottlesAndHandlesClockSkew() = runBlocking {
        val gate = StreamCoalescer.Gate(intervalMs = 33L)
        assertTrue(gate.shouldEmit(100L))
        assertFalse(gate.shouldEmit(110L))
        assertFalse(gate.shouldEmit(132L))
        assertTrue(gate.shouldEmit(133L))
        assertTrue(gate.shouldEmit(134L, forceFinal = true))
        // Negative elapsed (clock skew) recovers safely
        assertTrue(gate.shouldEmit(50L))
        gate.reset()
        assertTrue(gate.shouldEmit(60L))

        val out = StreamCoalescer.coalesce(flowOf("a", "b", "c"), intervalMs = 5L).toList()
        assertTrue(out.isNotEmpty())
        assertEquals("c", out.last())
    }
}
