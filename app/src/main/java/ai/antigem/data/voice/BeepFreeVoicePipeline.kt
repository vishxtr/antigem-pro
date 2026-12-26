package ai.antigem.data.voice

import android.content.Context
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 100% `SpeechRecognizer`-free continuous voice capture pipeline.
 *
 * Uses a single open [ContinuousMicSession] (`AudioRecord` + hardware AEC/NS/AGC),
 * adaptive ambient noise-floor + ZCR speech gating, and chunks completed utterances
 * into standard 16 kHz PCM16 mono WAV bytes ready for Whisper/Groq/OpenAI/Gemini STT.
 *
 * Because `SpeechRecognizer` is never started or restarted, Android 15 (Moto G54 5G)
 * can never play a mic-open or mic-close chime.
 */
class BeepFreeVoicePipeline(
    context: Context,
    private val sampleRateHz: Int = 16_000
) {
    private val mic = ContinuousMicSession(context, sampleRateHz = sampleRateHz)
    private val chunker = SpeechChunker()

    fun isRunning(): Boolean = mic.isRunning()

    fun start(
        preferSpeaker: Boolean = true,
        onUtteranceWav: (ByteArray) -> Unit
    ): Boolean {
        chunker.reset()
        return mic.start(preferSpeaker = preferSpeaker) { samples, count ->
            val pcm = chunker.onFrame(samples, count, System.currentTimeMillis())
            if (pcm != null) {
                onUtteranceWav(encodeWav16kMono(pcm, sampleRateHz))
            }
        }
    }

    fun stop() {
        mic.stop()
        chunker.reset()
    }

    /**
     * Pure-Kotlin VAD utterance chunker so speech capture, silence finalization,
     * and noise rejection are 100% unit-testable without Android hardware.
     */
    class SpeechChunker(
        private val minSpeechRms: Double = 900.0,
        private val endSilenceMs: Long = 700L,
        private val minUtteranceSamples: Int = 3_200, // 200 ms @ 16 kHz
        private val maxUtteranceSamples: Int = 160_000 // 10 s cap @ 16 kHz
    ) {
        private val buffer = ByteArrayOutputStream()
        private var inSpeech = false
        private var lastSpeechMs = 0L
        private var noiseFloor = 0.0
        private var floorCount = 0

        fun reset() {
            buffer.reset()
            inSpeech = false
            lastSpeechMs = 0L
            noiseFloor = 0.0
            floorCount = 0
        }

        fun onFrame(samples: ShortArray, count: Int, nowMs: Long): ByteArray? {
            if (count <= 0) return null
            val rms = ContinuousMicSession.computeRms(samples, count)
            val zcr = FullDuplexBargeInMonitor.computeZcr(samples, count)
            val threshold = if (floorCount >= 5) maxOf(minSpeechRms, noiseFloor * 2.4) else minSpeechRms
            val isSpeech = rms >= threshold && zcr in FullDuplexBargeInMonitor.MIN_SPEECH_ZCR..FullDuplexBargeInMonitor.MAX_SPEECH_ZCR

            if (isSpeech) {
                inSpeech = true
                lastSpeechMs = nowMs
                appendLittleEndian(samples, count)
            } else if (inSpeech) {
                // Keep short trailing silence for natural word endings.
                appendLittleEndian(samples, count)
                val silenceFor = (nowMs - lastSpeechMs).coerceAtLeast(0L)
                if (silenceFor >= endSilenceMs || buffer.size() / 2 >= maxUtteranceSamples) {
                    return finalizeIfLongEnough()
                }
            } else {
                noiseFloor = if (floorCount == 0) rms else (noiseFloor * 0.90) + (rms * 0.10)
                floorCount++
            }
            return null
        }

        private fun appendLittleEndian(samples: ShortArray, count: Int) {
            for (i in 0 until count) {
                val s = samples[i].toInt()
                buffer.write(s and 0xFF)
                buffer.write((s ushr 8) and 0xFF)
            }
        }

        private fun finalizeIfLongEnough(): ByteArray? {
            val out = buffer.toByteArray()
            buffer.reset()
            inSpeech = false
            return if (out.size / 2 >= minUtteranceSamples) out else null
        }
    }

    companion object {
        /** Wraps raw 16-bit signed little-endian mono PCM in a valid 44-byte RIFF/WAVE header. */
        fun encodeWav16kMono(pcmBytes: ByteArray, sampleRateHz: Int = 16_000): ByteArray {
            val dataLen = pcmBytes.size
            val totalLen = 36 + dataLen
            val byteRate = sampleRateHz * 2 // 1 channel * 16-bit (2 bytes)
            val out = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray(Charsets.US_ASCII))
            out.putInt(totalLen)
            out.put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("fmt ".toByteArray(Charsets.US_ASCII))
            out.putInt(16) // PCM chunk size
            out.putShort(1) // PCM format
            out.putShort(1) // Mono
            out.putInt(sampleRateHz)
            out.putInt(byteRate)
            out.putShort(2) // Block align
            out.putShort(16) // Bits per sample
            out.put("data".toByteArray(Charsets.US_ASCII))
            out.putInt(dataLen)
            out.put(pcmBytes)
            return out.array()
        }
    }
}
