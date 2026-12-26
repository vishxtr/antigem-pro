package ai.antigem.data.pro

import ai.antigem.data.jarvis.AndroidSpeechTranscriber
import ai.antigem.data.voice.SttUploadClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V20ZeroBeepTest {

    @Test
    fun earconMusicMuteGuardRespectsActiveMedia() {
        assertTrue(AndroidSpeechTranscriber.shouldMuteMusicForEarcon(fullDuplexEnabled = true, isMusicActive = false))
        assertFalse(AndroidSpeechTranscriber.shouldMuteMusicForEarcon(fullDuplexEnabled = true, isMusicActive = true))
        assertFalse(AndroidSpeechTranscriber.shouldMuteMusicForEarcon(fullDuplexEnabled = false, isMusicActive = false))
    }

    @Test
    fun sttEndpointNormalizesOpenAiAndGroqUrls() {
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            SttUploadClient.buildEndpoint("https://api.groq.com/openai/v1/")
        )
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            SttUploadClient.buildEndpoint("https://api.openai.com")
        )
        assertEquals(
            "https://custom.local/v1/audio/transcriptions",
            SttUploadClient.buildEndpoint("https://custom.local/v1/audio/transcriptions")
        )
    }
}
