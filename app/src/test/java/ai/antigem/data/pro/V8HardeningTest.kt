package ai.antigem.data.pro

import ai.antigem.data.automation.DeviceHealthWatchdog
import ai.antigem.data.automation.SensitivePackageGuard
import ai.antigem.data.voice.ContinuousMicSession
import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V8HardeningTest {

    @Test
    fun sensitivePackageGuardBlocksBankingUpiAuthAndOtp() {
        assertTrue(SensitivePackageGuard.isBlockedPackage("com.google.android.apps.nbu.paisa.user"))
        assertTrue(SensitivePackageGuard.isBlockedPackage("com.phonepe.app"))
        assertTrue(SensitivePackageGuard.isBlockedPackage("com.x8bit.bitwarden"))
        assertTrue(SensitivePackageGuard.isBlockedPackage("com.example.mybank"))
        assertFalse(SensitivePackageGuard.isBlockedPackage("ai.antipro"))
        assertFalse(SensitivePackageGuard.isBlockedPackage("com.termux"))

        assertTrue(SensitivePackageGuard.containsOtpOrPin("Your OTP is 482910. Do not share this code."))
        assertTrue(SensitivePackageGuard.shouldBlockScreenOrNotification("com.android.settings", "Enter UPI PIN"))
        assertFalse(SensitivePackageGuard.shouldBlockScreenOrNotification("ai.antipro", "Build successful"))
    }

    @Test
    fun handoffPacketBuilderRedactsSecretsAndAadhaarBeforeCloudHandoff() {
        val packet = HandoffPacketBuilder.build(
            HandoffPacketBuilder.HandoffInput(
                sourceAgent = AgentKind.OPENCODE,
                targetAgent = AgentKind.AGY,
                sourceChatId = "ses_abc123",
                reason = "switch",
                transcript = "leaked key sk-proj1234567890abcdef and ghp_1234567890abcdefghij aadhaar 1234 5678 9012"
            )
        )
        assertFalse(packet.text.contains("sk-proj1234567890abcdef"))
        assertFalse(packet.text.contains("ghp_1234567890abcdefghij"))
        assertFalse(packet.text.contains("1234 5678 9012"))
        assertTrue(packet.text.contains("[KEY_REDACTED]"))
        assertTrue(packet.text.contains("[AADHAAR_REDACTED]"))
    }

    @Test
    fun deviceHealthWatchdogClassifiesStorageLevelsCorrectly() {
        assertEquals(DeviceHealthWatchdog.StorageLevel.UNKNOWN, DeviceHealthWatchdog.classifyStorage(-1L))
        assertEquals(DeviceHealthWatchdog.StorageLevel.CRITICAL, DeviceHealthWatchdog.classifyStorage(100L * 1024 * 1024))
        assertEquals(DeviceHealthWatchdog.StorageLevel.LOW, DeviceHealthWatchdog.classifyStorage(1024L * 1024 * 1024))
        assertEquals(DeviceHealthWatchdog.StorageLevel.OK, DeviceHealthWatchdog.classifyStorage(10L * 1024 * 1024 * 1024))
    }

    @Test
    fun continuousMicRmsDistinguishesSilenceFromSpeech() {
        val silence = ShortArray(320) { 0 }
        val speech = ShortArray(320) { if (it % 2 == 0) 2000 else -2000 }
        assertEquals(0.0, ContinuousMicSession.computeRms(silence), 0.01)
        assertTrue(ContinuousMicSession.computeRms(speech) > 1500.0)
    }
}
