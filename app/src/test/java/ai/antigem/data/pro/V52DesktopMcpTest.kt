package ai.antigem.data.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class V52DesktopMcpTest {

    @Test
    fun desktopMcpInstallsRegistersAndCompiles() {
        val tmp = Files.createTempDirectory("v52_desk_").toFile()
        try {
            val script = DesktopMcpHelper.ensureInstalled(tmp)
            assertTrue(script.isFile)
            assertTrue(DesktopMcpHelper.defaultConfigFile(tmp).isFile)

            val oc = WebSearchMcpHelper.openCodeConfigFile(tmp)
            assertTrue(oc.isFile)
            assertTrue(oc.readText(Charsets.UTF_8).contains("antipro-desktop"))

            val skill = DesktopMcpHelper.defaultSkillFile(tmp)
            assertTrue(skill.isFile)
            val skillText = skill.readText(Charsets.UTF_8)
            assertTrue(skillText.contains("CLI first"))
            assertTrue(skillText.contains("desktop_tree"))
            assertTrue(skillText.contains("desktop_screenshot"))

            val body = script.readText(Charsets.UTF_8)
            assertTrue(body.contains("desktop_env_check"))
            assertTrue(body.contains("desktop_start"))
            assertTrue(body.contains("desktop_launch"))
            assertTrue(body.contains("desktop_tree"))
            assertTrue(body.contains("desktop_click"))
            assertTrue(body.contains("desktop_type"))
            assertTrue(body.contains("desktop_screenshot"))
            assertTrue(body.contains("desktop_stop"))

            val p = ProcessBuilder("python3", "-m", "py_compile", script.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().readText()
            assertEquals("py_compile failed: $out", 0, p.waitFor())
            assertTrue(body.contains("notify_preview"))
            assertTrue(body.contains("desktop_preview_update"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun desktopPreviewStateTracksLifecycle() {
        DesktopPreviewState.reset()
        DesktopPreviewState.update(active = true, lastAction = "click [2] Submit", framePath = "/tmp/p.png", elementCount = 2)
        val s1 = DesktopPreviewState.state.value
        assertTrue(s1.active)
        assertTrue(s1.visible)
        assertEquals(2, s1.elementCount)
        assertEquals("/tmp/p.png", s1.lastFramePath)

        DesktopPreviewState.toggleLive()
        assertTrue(!DesktopPreviewState.state.value.liveEnabled)

        DesktopPreviewState.update(active = false, lastAction = "stopped", elementCount = 0)
        assertTrue(!DesktopPreviewState.state.value.visible)
        DesktopPreviewState.reset()
    }
}
