package ai.antigem.data.pro

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V50OpenCodeFreeSearchTest {

    @Test
    fun serverScriptContainsBothFreeToolsAndDirectFallbacks() {
        val py = WebSearchMcpHelper.buildServerScript("/tmp/antipro.sock")
        assertTrue(py.contains("antipro_web_search"))
        assertTrue(py.contains("antipro_web_fetch"))
        assertTrue(py.contains("lite.duckduckgo.com"))
        assertTrue(py.contains("en.wikipedia.org"))
        assertTrue(py.contains("https://r.jina.ai/"))
    }

    @Test
    fun ensureInstalledWritesBothAgentsMcpAndOpenCodeConfig() {
        val home = Files.createTempDirectory("v50_home_").toFile()
        try {
            assertTrue(WebSearchMcpHelper.ensureInstalled(home, "/tmp/test.sock"))
            val script = WebSearchMcpHelper.defaultScriptFile(home)
            val mcpCfg = WebSearchMcpHelper.defaultConfigFile(home)
            val ocCfg = WebSearchMcpHelper.openCodeConfigFile(home)
            assertTrue(script.isFile)
            assertTrue(mcpCfg.isFile)
            assertTrue(ocCfg.isFile)
            val ocText = ocCfg.readText(Charsets.UTF_8)
            assertTrue("got: $ocText", ocText.contains("antipro-web-search"))
            assertTrue("got: $ocText", ocText.contains("\"type\":\"local\"") || ocText.contains("\"type\": \"local\""))
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun generatedPythonScriptCompilesCleanly() {
        val dir = Files.createTempDirectory("v50_py_").toFile()
        try {
            val pyFile = File(dir, "server.py")
            pyFile.writeText(WebSearchMcpHelper.buildServerScript("/tmp/test.sock"))
            val proc = ProcessBuilder("python3", "-m", "py_compile", pyFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()
            assertTrue("python3 py_compile failed ($exit): $out", exit == 0)
        } finally {
            dir.deleteRecursively()
        }
    }
}
