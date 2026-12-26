package ai.antigem.data.pro

import ai.antigem.data.voice.BeepFreeVoicePipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

class V19BeepFreeTest {

    @Test
    fun encodeWav16kMonoWritesValidRiffHeader() {
        val pcm = ByteArray(640) { (it and 0x7F).toByte() }
        val wav = BeepFreeVoicePipeline.encodeWav16kMono(pcm, sampleRateHz = 16_000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, bb.getShort(22).toInt()) // Mono
        assertEquals(16_000, bb.getInt(24)) // Sample rate
        assertEquals(16, bb.getShort(34).toInt()) // Bits per sample
        assertEquals(pcm.size, bb.getInt(40)) // Data size
    }

    @Test
    fun speechChunkerCapturesSpeechAndFinalizesAfterSilence() {
        val chunker = BeepFreeVoicePipeline.SpeechChunker(
            minSpeechRms = 800.0,
            endSilenceMs = 500L,
            minUtteranceSamples = 320
        )
        val quiet = ShortArray(320) { 10 }
        val speech = ShortArray(320) { i -> (sin(2.0 * Math.PI * 500.0 * i / 16000.0) * 5000).toInt().toShort() }

        // Ambient silence produces no chunk
        assertNull(chunker.onFrame(quiet, quiet.size, 0L))
        assertNull(chunker.onFrame(quiet, quiet.size, 20L))

        // Speech frames accumulate
        assertNull(chunker.onFrame(speech, speech.size, 100L))
        assertNull(chunker.onFrame(speech, speech.size, 120L))

        // Silence past endSilenceMs finalizes and returns raw PCM
        val out = chunker.onFrame(quiet, quiet.size, 700L)
        assertNotNull(out)
        assertTrue(out!!.size >= 640)
    }

    @Test
    fun swarmWorktreeManagerBuildsIsolatedPathsAndArgs() {
        val repo = File("/tmp/demo-repo")
        val path = SwarmWorktreeManager.worktreePath(repo, "Agent #1!")
        assertTrue(path.path.endsWith(".worktrees/swarm-agent__1_"))
        val add = SwarmWorktreeManager.buildAddArgs(repo, "opencode", "main")
        assertTrue(add.contains("worktree"))
        assertTrue(add.contains("add"))
        assertTrue(add.contains("swarm/opencode"))
    }
}
