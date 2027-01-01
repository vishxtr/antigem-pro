package ai.antigem.data.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class V57FullStackTest {

    @Before
    fun setUp() {
        SemanticMemoryIndex.clearForTests()
        OfflineActionQueue.clearForTests()
    }

    @Test
    fun semanticMemoryIndexRanksRelevantDocsFirst() {
        SemanticMemoryIndex.upsert("d1", "chat", "Termux X11 desktop setup with xdotool and scrot automation")
        SemanticMemoryIndex.upsert("d2", "note", "Grocery list milk eggs bread paneer tomatoes")
        SemanticMemoryIndex.upsert("d3", "fix", "Solved apt-get exit 100 by running dpkg --configure -a")

        val x11Hits = SemanticMemoryIndex.search("x11 automation xdotool")
        assertTrue(x11Hits.isNotEmpty())
        assertEquals("d1", x11Hits.first().id)

        val aptHits = SemanticMemoryIndex.search("dpkg exit 100")
        assertTrue(aptHits.isNotEmpty())
        assertEquals("d3", aptHits.first().id)
    }

    @Test
    fun offlineActionQueueRetriesAndDropsAfterMaxAttempts() {
        val tmpDir = File.createTempFile("antipro-q-", "").apply { delete(); mkdirs() }
        try {
            OfflineActionQueue.init(tmpDir)
            OfflineActionQueue.enqueue("sync", "ok-item", maxAttempts = 2)
            OfflineActionQueue.enqueue("sync", "flaky-item", maxAttempts = 2)
            assertEquals(2, OfflineActionQueue.pending().size)

            val (ok1, fail1) = OfflineActionQueue.processBatch { it.payload == "ok-item" }
            assertEquals(1, ok1)
            assertEquals(1, fail1)
            assertEquals(1, OfflineActionQueue.pending().size)
            assertEquals(1, OfflineActionQueue.pending().first().attempts)

            val (ok2, fail2) = OfflineActionQueue.processBatch { false }
            assertEquals(0, ok2)
            assertEquals(1, fail2)
            assertEquals(0, OfflineActionQueue.pending().size) // dropped after maxAttempts=2
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun wakeWordVadEngineRejectsSilenceAndDetectsSpeechLikeSine() {
        val silence = FloatArray(640) { 0f }
        assertFalse(WakeWordVadEngine.isLikelySpeechFrame(silence))

        // 800 Hz sine @ 16 kHz -> ZCR ~0.10 (inside typical voiced speech range)
        val speechLike = FloatArray(640) { i -> (0.25 * sin(2.0 * PI * 800.0 * i / 16000.0)).toFloat() }
        assertTrue(WakeWordVadEngine.isLikelySpeechFrame(speechLike))

        val tmpDir = File.createTempFile("antipro-vad-", "").apply { delete(); mkdirs() }
        try {
            val st = WakeWordVadEngine.status(tmpDir)
            assertFalse(st.tenVadInstalled)
            assertFalse(st.kwsModelInstalled)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
