package ai.antigem.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class GapClosureTest {

    private lateinit var tempHome: File

    @Before
    fun setUp() {
        tempHome = createTempDirectory("antipro_gap_").toFile()
        UiMacroStore.clearForTests()
        MacroRecorder.clearForTests()
    }

    @Test
    fun macroRecorderCapturesDeduplicatesAndSaves() {
        UiMacroStore.init(tempHome)
        assertTrue(MacroRecorder.start("Open WiFi"))
        assertTrue(MacroRecorder.recording.value)

        MacroRecorder.onEvent("window", "com.android.settings", "Settings")
        MacroRecorder.onEvent("click", "com.android.settings", "Network")
        // Duplicate step should be ignored
        MacroRecorder.onEvent("click", "com.android.settings", "Network")
        MacroRecorder.onEvent("click", "com.android.settings", "Wi-Fi")

        assertEquals(3, MacroRecorder.stepCount())
        val saved = MacroRecorder.stopAndSave()
        assertFalse(MacroRecorder.recording.value)
        assertNotNull(saved)
        assertEquals("open_wifi", saved!!.name)
        assertTrue(saved.actionsJson.contains("Network"))
        assertTrue(saved.actionsJson.contains("Wi-Fi"))
        assertEquals(1, UiMacroStore.list().size)
    }
}
