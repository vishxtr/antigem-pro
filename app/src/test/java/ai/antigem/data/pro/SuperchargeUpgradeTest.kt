package ai.antigem.data.pro

import ai.antigem.data.ipc.ProEventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SuperchargeUpgradeTest {

    @Before
    fun setUp() {
        ProEventBus.clearForTests()
    }

    @Test
    fun eventBusSnapshotUpdatesLockFreeAndCoalescesBursts() {
        assertTrue(ProEventBus.snapshot.value.isEmpty())
        val first = ProEventBus.publishCoalesced("ui.progress", "1%", "test", minIntervalMs = 500L)
        assertNotNull(first)
        val throttled = ProEventBus.publishCoalesced("ui.progress", "2%", "test", minIntervalMs = 500L)
        assertNull(throttled)
        assertEquals(1, ProEventBus.snapshot.value.size)
        assertEquals("1%", ProEventBus.snapshot.value.first().payload)
    }

    @Test
    fun eventBusTracksZeroDropsUnderNormalLoad() {
        ProEventBus.publish("quota.hit", "AGY|429", "jarvis")
        ProEventBus.publish("task.done", "build ok", "gradle")
        assertEquals(0L, ProEventBus.droppedCount())
        assertEquals(2, ProEventBus.snapshot.value.size)
    }

    @Test
    fun toolOutputTrimmerPreservesErrorsAndShrinksPayload() {
        val raw = buildString {
            repeat(200) { i ->
                if (i == 95) appendLine("e: Foo.kt:12 Unresolved reference bar")
                else appendLine("verbose compiler output line number $i padding text")
            }
        }
        val trimmed = ToolOutputTrimmer.trimKotlin(raw, maxChars = 1200)
        assertTrue(trimmed.length <= 1250)
        assertTrue(trimmed.contains("Unresolved reference bar"))
        assertTrue(trimmed.contains("trimmed"))
    }

    @Test
    fun outboundScannerRedactsApiKeysAndAadhaar() {
        val sample = "key sk-proj1234567890abcdef and ghp_1234567890abcdefghij aadhaar 1234 5678 9012"
        val out = ToolOutputTrimmer.scanAndRedactOutboundKotlin(sample)
        assertFalse(out.contains("sk-proj1234567890abcdef"))
        assertFalse(out.contains("ghp_1234567890abcdefghij"))
        assertFalse(out.contains("1234 5678 9012"))
        assertTrue(out.contains("[KEY_REDACTED]"))
        assertTrue(out.contains("[AADHAAR_REDACTED]"))
    }

    @Test
    fun keystoreCryptoRecognizesPrefixAndPassesPlaintextSafelyOnJvm() {
        assertFalse(KeystoreCrypto.isEncrypted("sk-plain"))
        assertTrue(KeystoreCrypto.isEncrypted("enc:v1:AAAA"))
        assertEquals("sk-plain", KeystoreCrypto.encryptOrPlain("sk-plain"))
        assertEquals("sk-plain", KeystoreCrypto.decryptOrRaw("sk-plain"))
    }
}
