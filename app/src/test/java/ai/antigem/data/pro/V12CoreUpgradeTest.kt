package ai.antigem.data.pro

import ai.antigem.data.voice.GeminiLiveSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class V12CoreUpgradeTest {

    @Test
    fun localhostAuthEnforcesTokenAndLoopbackOrigin() {
        val tok = "a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6"
        assertTrue(LocalhostAuth.isAuthorized(tok, "Bearer $tok", "http://127.0.0.1:4096", "localhost:1242"))
        assertFalse(LocalhostAuth.isAuthorized(tok, "Bearer wrongtoken", "http://127.0.0.1:4096"))
        assertFalse(LocalhostAuth.isAuthorized(tok, "Bearer $tok", "https://evil.example.com"))
        assertFalse(LocalhostAuth.isAuthorized(tok, null, "http://127.0.0.1:4096"))
        assertTrue(LocalhostAuth.isLoopbackHostOrOrigin("http://localhost:8770", allowBlank = false))
        assertFalse(LocalhostAuth.isLoopbackHostOrOrigin("http://192.168.1.5:4096", allowBlank = false))
    }

    @Test
    fun turnCheckpointStoreSavesLoadsAndSanitizesIds() {
        TurnCheckpointStore.clearForTests()
        val tmp = Files.createTempDirectory("antipro-cp-test").toFile()
        try {
            TurnCheckpointStore.init(tmp)
            assertNull(TurnCheckpointStore.load("missing"))
            assertTrue(TurnCheckpointStore.save("ses/../weird!", "OpenCode", "Fixed bug\nwith newline", ts = 12345L))
            val cp = TurnCheckpointStore.load("ses/../weird!")
            assertNotNull(cp)
            assertEquals("opencode", cp?.agent)
            assertEquals(12345L, cp?.ts)
            assertTrue(cp?.summary?.contains("Fixed bug with newline") == true)
        } finally {
            tmp.deleteRecursively()
            TurnCheckpointStore.clearForTests()
        }
    }

    @Test
    fun geminiLiveBuildSetupContainsCompressionAndResumption() {
        val json = GeminiLiveSession.buildSetupJson(
            model = "models/gemini-2.0-flash-exp",
            systemPrompt = "Be concise",
            resumptionHandle = "handle_xyz"
        )
        assertTrue(json.contains("contextWindowCompression"))
        assertTrue(json.contains("slidingWindow"))
        assertTrue(json.contains("sessionResumption"))
        assertTrue(json.contains("handle_xyz"))
        assertTrue(json.contains("AUDIO"))
    }
}
