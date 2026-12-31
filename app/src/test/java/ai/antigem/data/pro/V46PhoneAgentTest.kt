package ai.antigem.data.pro

import ai.antigem.data.automation.AndroidIntentShortcuts
import ai.antigem.data.automation.DeviceSafetyPolicy
import ai.antigem.data.automation.PhoneAgentNotifications
import ai.antigem.data.automation.PhoneFastPathRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class V46PhoneAgentTest {

    @Before
    fun setUp() {
        PhoneAgentNotifications.clearForTests()
    }

    @Test
    fun fastPathParsesEnglishAndHinglishSingleIntentCommands() {
        assertEquals(PhoneFastPathRouter.Action.OpenApp("YouTube"), PhoneFastPathRouter.parse("open YouTube"))
        assertEquals(PhoneFastPathRouter.Action.OpenApp("WhatsApp"), PhoneFastPathRouter.parse("WhatsApp kholo"))
        assertEquals(PhoneFastPathRouter.Action.CloseApp("Instagram"), PhoneFastPathRouter.parse("close Instagram"))
        assertEquals(PhoneFastPathRouter.Action.CloseApp("Chrome"), PhoneFastPathRouter.parse("Chrome band karo"))
        assertEquals(PhoneFastPathRouter.Action.OpenShortcut("accounts"), PhoneFastPathRouter.parse("accounts settings"))
        assertEquals(PhoneFastPathRouter.Action.OpenShortcut("hotspot"), PhoneFastPathRouter.parse("open hotspot"))
        assertEquals(PhoneFastPathRouter.Action.GlobalNav("home"), PhoneFastPathRouter.parse("go home"))
        assertEquals(PhoneFastPathRouter.Action.GlobalNav("back"), PhoneFastPathRouter.parse("peeche jao"))
        assertEquals(PhoneFastPathRouter.Action.Volume("up"), PhoneFastPathRouter.parse("awaz badhao"))
        assertEquals(PhoneFastPathRouter.Action.Flashlight(true), PhoneFastPathRouter.parse("torch jalao"))
        assertEquals(PhoneFastPathRouter.Action.Flashlight(false), PhoneFastPathRouter.parse("torch band karo"))
        assertEquals(PhoneFastPathRouter.Action.Dial("+919876543210"), PhoneFastPathRouter.parse("call +91 98765-43210"))
        assertEquals(PhoneFastPathRouter.Action.ReadNotifications, PhoneFastPathRouter.parse("check notifications"))
        assertEquals(PhoneFastPathRouter.Action.RunMacro("morning"), PhoneFastPathRouter.parse("run macro morning"))
    }

    @Test
    fun fastPathDefersMultiClauseAndContactNamesToLlm() {
        assertNull(PhoneFastPathRouter.parse("open YouTube and play lo-fi music"))
        assertNull(PhoneFastPathRouter.parse("WhatsApp kholo aur Rahul ko message bhejo"))
        assertNull(PhoneFastPathRouter.parse("call Mom"))
        assertNull(PhoneFastPathRouter.parse("what is the weather today?"))
    }

    @Test
    fun intentShortcutsAndDeepLinksValidateProperly() {
        assertNotNull(AndroidIntentShortcuts.resolveAction("accounts"))
        assertNotNull(AndroidIntentShortcuts.resolveAction("sync"))
        assertNotNull(AndroidIntentShortcuts.resolveAction("hotspot"))
        assertNotNull(AndroidIntentShortcuts.resolveAction("vpn"))
        assertNotNull(AndroidIntentShortcuts.resolveAction("notification_access"))
        assertNull(AndroidIntentShortcuts.resolveAction("nonexistent_panel"))

        assertTrue(AndroidIntentShortcuts.isAllowedDeepLinkScheme("https://example.com"))
        assertTrue(AndroidIntentShortcuts.isAllowedDeepLinkScheme("tel:+919876543210"))
        assertTrue(AndroidIntentShortcuts.isAllowedDeepLinkScheme("upi://pay?pa=test@upi"))
        assertTrue(AndroidIntentShortcuts.isAllowedDeepLinkScheme("whatsapp://send?text=hi"))
        assertFalse(AndroidIntentShortcuts.isAllowedDeepLinkScheme("javascript:alert(1)"))
        assertFalse(AndroidIntentShortcuts.isAllowedDeepLinkScheme("file:///etc/passwd"))
        assertFalse(AndroidIntentShortcuts.isAllowedDeepLinkScheme("intent://foo"))
    }

    @Test
    fun appMatcherPrioritizesExactThenPrefixThenSubstring() {
        val apps = listOf(
            "YouTube Music" to "com.google.android.apps.youtube.music",
            "YouTube" to "com.google.android.youtube",
            "WhatsApp" to "com.whatsapp"
        )
        assertEquals("com.google.android.youtube", AndroidIntentShortcuts.resolveAppPackageName("youtube", apps)?.second)
        assertEquals("com.whatsapp", AndroidIntentShortcuts.resolveAppPackageName("whats", apps)?.second)
        assertEquals("com.google.android.apps.youtube.music", AndroidIntentShortcuts.resolveAppPackageName("music", apps)?.second)
        assertNull(AndroidIntentShortcuts.resolveAppPackageName("nonexistentapp", apps))
    }

    @Test
    fun notificationsRedactsOtpAndBankingContentLocally() {
        val safe = PhoneAgentNotifications.recordInternal(
            key = "k1",
            packageName = "com.whatsapp",
            rawTitle = "Rahul",
            rawText = "Meeting at 5pm",
            postedAtMs = 1000L,
            canReply = true
        )
        assertNotNull(safe)
        assertEquals("Meeting at 5pm", safe!!.text)
        assertTrue(safe.canReply)

        val otp = PhoneAgentNotifications.recordInternal(
            key = "k2",
            packageName = "com.google.android.apps.messaging",
            rawTitle = "VK-HDFCBK",
            rawText = "Your OTP is 482910 for transaction",
            postedAtMs = 2000L,
            canReply = true
        )
        assertNotNull(otp)
        assertFalse(otp!!.text.contains("482910"))
        assertFalse(otp.canReply)

        assertEquals(2, PhoneAgentNotifications.recent(10).size)
        assertEquals(1, PhoneAgentNotifications.recent(10, "whatsapp").size)
    }

    @Test
    fun safetyPolicyBlocksDestructiveShellCommands() {
        assertTrue(DeviceSafetyPolicy.classifyShellCommand("rm -rf /").blocked)
        assertEquals(DeviceSafetyPolicy.Tier.TIER_1, DeviceSafetyPolicy.classifyShellCommand("am force-stop com.instagram.android").tier)
        assertTrue(DeviceSafetyPolicy.classifyShellCommand("pm list packages").allowedWithoutPrompt)
    }
}
