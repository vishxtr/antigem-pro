package ai.antigem.data.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V22EcosystemTest {

    @Test
    fun localModelRegistryDetectsModelsAndCapsThreadsForMotoG54() {
        val home = kotlin.io.path.createTempDirectory("antipro-v22-models").toFile()
        try {
            assertEquals(2, LocalModelRegistry.recommendedMobileThreads(8)) // Dimensity 7020
            assertEquals(1, LocalModelRegistry.recommendedMobileThreads(2))

            val initial = LocalModelRegistry.inspectAll(home, freeSpaceMb = 10_000L)
            assertEquals(10, initial.size)
            assertTrue(initial.all { it.status == LocalModelRegistry.Status.MISSING })

            // Low storage flags large models safely
            val low = LocalModelRegistry.inspectAll(home, freeSpaceMb = 100L)
            assertTrue(low.any { it.status == LocalModelRegistry.Status.LOW_STORAGE })

            // Install silero_vad.onnx stub >= 1 MB (matches tightened partial-download guard)
            val vadFile = File(home, ".agents/models/silero_vad.onnx").apply { parentFile?.mkdirs() }
            vadFile.writeBytes(ByteArray(1_050_000) { 7 })
            val updated = LocalModelRegistry.inspectAll(home, freeSpaceMb = 10_000L)
            assertEquals(LocalModelRegistry.Status.READY, updated.first { it.spec.id == "silero_vad" }.status)
            assertTrue(LocalModelRegistry.summaryLine(home).contains("1/10 ready"))
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun bloodBrowserGuardBlocksSensitiveAndPrivateUrls() {
        assertTrue(BloodBrowserMcpHelper.isSafePublicUrl("https://kotlinlang.org/docs/home.html"))
        assertTrue(BloodBrowserMcpHelper.isSafePublicUrl("https://github.com/context-dot-dev/blood-browser"))
        assertNotNull(BloodBrowserMcpHelper.buildMarkdownFetchArgs("/bin/blood-browser", "https://example.com"))

        // Sensitive / private / non-http must be blocked
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://127.0.0.1:8080/admin"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://192.168.1.1/router"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("https://accounts.google.com/signin"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("https://netbanking.hdfcbank.com"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("https://paytm.com/checkout"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("file:///etc/passwd"))
        assertNull(BloodBrowserMcpHelper.buildMarkdownFetchArgs("/bin/blood-browser", "https://netbanking.sbi"))
    }

    @Test
    fun providerPresetsAndCompactDispatcherAreValid() {
        assertTrue(ProviderVaultPresets.ALL.size >= 5)
        assertTrue(ProviderVaultPresets.ALL.all { it.baseUrl.startsWith("https://") && it.model.isNotBlank() })

        assertTrue(CompactToolDispatcher.isValidAction("blood_check"))
        assertFalse(CompactToolDispatcher.isValidAction("delete_everything"))
        val (ok, msg) = CompactToolDispatcher.dispatchLocal("blood_check", "https://example.com")
        assertTrue(ok)
        assertEquals("SAFE_PUBLIC_URL", msg)
        val (badOk, _) = CompactToolDispatcher.dispatchLocal("unknown_op")
        assertFalse(badOk)
    }
}
