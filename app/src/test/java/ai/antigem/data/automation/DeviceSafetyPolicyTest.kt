package ai.antigem.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSafetyPolicyTest {

    @Test
    fun safeUiStepsAreTier0() {
        val tap = DeviceSafetyPolicy.classifyStep("tap")
        val wait = DeviceSafetyPolicy.classifyStep("android_wait_for")
        val launch = DeviceSafetyPolicy.classifyStep("launch_app", packageName = "org.mozilla.firefox")
        assertEquals(DeviceSafetyPolicy.Tier.TIER_0, tap.tier)
        assertEquals(DeviceSafetyPolicy.Tier.TIER_0, wait.tier)
        assertEquals(DeviceSafetyPolicy.Tier.TIER_0, launch.tier)
        assertTrue(tap.allowedWithoutPrompt)
        assertFalse(launch.blocked)
    }

    @Test
    fun sensitiveBankLaunchIsTier2Blocked() {
        val verdict = DeviceSafetyPolicy.classifyStep("launch_app", packageName = "com.example.mybank")
        assertEquals(DeviceSafetyPolicy.Tier.TIER_2, verdict.tier)
        assertTrue(verdict.blocked)
    }

    @Test
    fun destructiveShellIsTier2Blocked() {
        assertTrue(DeviceSafetyPolicy.classifyShellCommand("rm -rf /sdcard").blocked)
        assertTrue(DeviceSafetyPolicy.classifyShellCommand("pm clear ai.antigem").blocked)
        assertTrue(DeviceSafetyPolicy.classifyShellCommand("pm uninstall --user 0 ai.antigem").blocked)
        assertTrue(DeviceSafetyPolicy.classifyShellCommand("pm clear ai.antipro").blocked)
        assertTrue(DeviceSafetyPolicy.classifyShellCommand("pm uninstall --user 0 ai.antipro").blocked)
    }

    @Test
    fun systemModifyingShellIsTier1() {
        assertEquals(
            DeviceSafetyPolicy.Tier.TIER_1,
            DeviceSafetyPolicy.classifyShellCommand("pm install /tmp/test.apk").tier
        )
        assertEquals(
            DeviceSafetyPolicy.Tier.TIER_1,
            DeviceSafetyPolicy.classifyShellCommand("settings put global stay_on_while_plugged_in 3").tier
        )
    }
}
