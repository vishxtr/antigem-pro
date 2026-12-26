package ai.antigem.data.pro

import ai.antigem.data.voice.OnnxVadAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V15ReleaseUpgradeTest {

    @Test
    fun onnxVadAdapterDetectsExternalModelsAndFallsBackToDsp() {
        val home = kotlin.io.path.createTempDirectory("antipro-v15-onnx").toFile()
        try {
            val missing = OnnxVadAdapter.inspect(home)
            assertFalse(missing.sileroVadPresent)
            assertFalse(missing.wakeWordPresent)
            assertTrue(missing.activeEngineLabel().contains("DSP Fallback"))

            val dir = OnnxVadAdapter.ensureModelsDir(home)
            File(dir, OnnxVadAdapter.SILERO_FILENAME).writeBytes(ByteArray(2_048) { 1 })
            val present = OnnxVadAdapter.inspect(home)
            assertTrue(present.sileroVadPresent)
            assertEquals(2_048L, present.sileroVadBytes)
            assertTrue(present.activeEngineLabel().contains("Silero ONNX ready"))
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun quickDockProvidesAllFiveHindiAndEnglishTabs() {
        val tabs = ProHindiLabels.quickDockTabs()
        assertEquals(5, tabs.size)
        assertEquals("Home", tabs[0].en)
        assertEquals("होम", tabs[0].hi)
        assertEquals("चैट", tabs[1].hi)
        assertEquals("लाइव", tabs[2].hi)
        assertEquals("काम", tabs[3].hi)
        assertEquals("और", tabs[4].hi)
    }
}
