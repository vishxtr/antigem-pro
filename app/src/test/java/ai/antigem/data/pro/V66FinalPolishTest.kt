package ai.antigem.data.pro

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class V66FinalPolishTest {

    private lateinit var tmpDir: File

    @Before
    fun setUp() {
        tmpDir = createTempDirectory("v66_polish_").toFile()
        SemanticMemoryIndex.clearForTests()
    }

    @After
    fun tearDown() {
        SemanticMemoryIndex.clearForTests()
        tmpDir.deleteRecursively()
    }

    @Test
    fun semanticMemoryIndexPersistsAcrossRestarts() {
        SemanticMemoryIndex.init(tmpDir)
        SemanticMemoryIndex.upsert("mem:1", "note", "Moto G54 5G runs AntiGem Pro smoothly")
        SemanticMemoryIndex.upsert("fix:2", "fix", "Keep boundLocalSocket strong ref in UnixIpcServer")
        assertEquals(2, SemanticMemoryIndex.size())

        // Simulate app restart
        SemanticMemoryIndex.clearForTests()
        assertEquals(0, SemanticMemoryIndex.size())
        SemanticMemoryIndex.init(tmpDir)
        assertEquals(2, SemanticMemoryIndex.size())

        val hits = SemanticMemoryIndex.search("boundLocalSocket", limit = 3)
        assertTrue(hits.any { it.id == "fix:2" })
    }

    @Test
    fun desktopTreeReturnsStructuredJsonAndSdkIncludesBloodMotion() {
        val desktopPy = DesktopMcpHelper.buildServerScript("/tmp/test.sock")
        assertTrue(desktopPy.contains("\"mode\": \"xdotool_fallback\""))
        assertTrue(desktopPy.contains("\"mode\": \"error\""))

        val sdkPy = CodeModeSdkHelper.buildSdkScript("/tmp/test.sock")
        assertTrue(sdkPy.contains("def bloodmotion_status("))
        assertTrue(sdkPy.contains("\"bloodmotion_status\""))
    }
}
