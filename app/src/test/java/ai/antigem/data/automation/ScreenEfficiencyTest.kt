package ai.antigem.data.automation

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class ScreenEfficiencyTest {

    private lateinit var tempHome: File

    @Before
    fun setUp() {
        tempHome = createTempDirectory("antipro_screen_").toFile()
        ScreenWatcherState.clearForTests()
        TokenSavingsTracker.reset()
        UiMacroStore.clearForTests()
    }

    @Test
    fun redactorMasksPasswordsOtpsAndSecrets() {
        assertEquals("••••••", SensitiveScreenRedactor.redactText("supersecret", isPassword = true))
        val otp = SensitiveScreenRedactor.redactText("Your OTP is 482910 for login")
        assertTrue(otp.contains("[OTP_REDACTED]"))
        assertFalse(otp.contains("482910"))
        val secret = SensitiveScreenRedactor.redactText("token=abcdefghijklmnop1234")
        assertTrue(secret.contains("[SECRET_REDACTED]"))
    }

    @Test
    fun screenWatcherRecordsRedactsAndMatches() {
        ScreenWatcherState.record(0, "notif", "com.android.mms", "Your verification code is 991234")
        val hit = ScreenWatcherState.findMatchSince(0L, "verification")
        assertNotNull(hit)
        assertTrue(hit!!.text.contains("[OTP_REDACTED]"))
        assertFalse(hit.text.contains("991234"))
    }

    @Test
    fun tokenSavingsTracksAvoidanceAndDiffs() {
        TokenSavingsTracker.recordCompactTree(200)
        TokenSavingsTracker.recordDiff(400, 40)
        TokenSavingsTracker.recordMacroRun(3)
        val snap = TokenSavingsTracker.snapshot.value
        assertEquals(1, snap.compactReads)
        assertEquals(1, snap.diffReads)
        assertEquals(1, snap.macroRuns)
        assertEquals(100, snap.avoidancePercent)
        assertTrue(snap.estimatedSavedTokens > 5_000L)
    }

    @Test
    fun macroStorePersistsAndIncrementsRuns() {
        UiMacroStore.init(tempHome)
        val rawActions = """[{"tool":"global_action","args":{"action":"home"}}]"""
        val saved = UiMacroStore.saveRawJson("Go Home!", "Return to launcher", "com.android.launcher", rawActions)
        assertEquals("go_home_", saved.name)
        UiMacroStore.recordRun("go_home_")
        assertEquals(1, UiMacroStore.get("go_home_")?.runCount)
    }
}
