package ai.antigem.data.jarvis

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import ai.antigem.data.audio.SpeechTranscriber
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.pro.TinyAsrEngine
import ai.antigem.data.pro.TinyAsrJni
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Low-latency, zero-allocation, zero-beep offline microphone [SpeechTranscriber]
 * powered by Telegram TinyASR (`libtinyasr_jni.so`, Apache-2.0, ARM64 NEON).
 *
 * v40 low-level optimizations:
 * - 40 ms read chunks (`CHUNK_SAMPLES = 640`) for 2.5× faster onset/offset tracking.
 * - 550 ms silence end-of-utterance gate (cuts ~400 ms dead wait per turn vs 950 ms).
 * - Primitive `FloatArray` utterance buffer (eliminates 16,000 boxed `Float` allocations/sec).
 * - 240 ms primitive pre-roll ring buffer so the first syllable of every sentence is preserved.
 * - Adaptive EMA noise-floor VAD threshold for quiet bedrooms and noisy rooms alike.
 * - Non-blocking decode worker channel so `AudioRecord.read()` never drops frames during decode.
 */
class TinyAsrTranscriber(
    context: Context,
    private val language: () -> String
) : SpeechTranscriber {

    companion object {
        const val SAMPLE_RATE_HZ = TinyAsrEngine.SAMPLE_RATE_HZ
        const val CHUNK_SAMPLES = 640 // 40 ms @ 16 kHz
        const val PRE_ROLL_SAMPLES = 3_840 // 240 ms @ 16 kHz
        const val MIN_SPEECH_RMS_THRESHOLD = 0.012f
        const val MIN_NOISE_FLOOR = 0.004f
        const val MAX_NOISE_FLOOR = 0.03f
        const val INITIAL_NOISE_FLOOR = 0.006f
        const val NOISE_MULTIPLIER = 2.8f
        const val END_SILENCE_MS = 550L
        const val SHORT_UTTERANCE_END_SILENCE_MS = 420L
        const val LONG_UTTERANCE_END_SILENCE_MS = 620L
        const val SHORT_UTTERANCE_THRESHOLD_SAMPLES = (SAMPLE_RATE_HZ * 12) / 10 // 1.2 s @ 16 kHz
        const val MIN_UTTERANCE_SAMPLES = SAMPLE_RATE_HZ / 4 // 250 ms
        const val MAX_UTTERANCE_SAMPLES = SAMPLE_RATE_HZ * 25 // 25 s bounded RAM

        /** Adaptive end-of-turn silence: snappier for short commands (<1.2 s), patient for longer speech & SmartTurn continuation cues. */
        fun effectiveEndSilenceMs(utteranceSamples: Int, lastTranscript: String = ""): Long {
            val hw = ai.antigem.data.pro.HardwareControlStore.current()
            val base = if (utteranceSamples < SHORT_UTTERANCE_THRESHOLD_SAMPLES) {
                hw.shortTurnSilenceMs
            } else {
                hw.longTurnSilenceMs
            }
            if (lastTranscript.isBlank()) return base
            val decision = ai.antigem.data.pro.SmartTurnScorer.score(lastTranscript, silenceMs = base, baseEndSilenceMs = base)
            return if (decision.verdict == ai.antigem.data.pro.SmartTurnScorer.TurnVerdict.WAIT_MORE) {
                base + decision.recommendedExtraWaitMs
            } else {
                base
            }
        }

        /** Pure-Kotlin RMS helper for unit testing and adaptive VAD gating. */
        fun computeRms(samples: FloatArray, count: Int = samples.size): Float {
            val n = count.coerceIn(0, samples.size)
            if (n == 0) return 0f
            var sumSq = 0.0
            for (i in 0 until n) {
                val v = samples[i]
                if (v.isFinite()) sumSq += v * v
            }
            return sqrt(sumSq / n).toFloat()
        }

        /** Updates EMA noise floor during non-speech frames. */
        fun updateNoiseFloor(current: Float, frameRms: Float): Float {
            val safeFloor = if (current.isFinite()) current.coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR) else INITIAL_NOISE_FLOOR
            if (!frameRms.isFinite() || frameRms < 0f) return safeFloor
            val alpha = if (frameRms < safeFloor) 0.12f else 0.04f
            return (safeFloor * (1f - alpha) + frameRms * alpha).coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
        }

        /** Computes adaptive speech RMS threshold from the current noise floor. */
        fun adaptiveThreshold(noiseFloor: Float): Float {
            val safe = if (noiseFloor.isFinite()) noiseFloor.coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR) else INITIAL_NOISE_FLOOR
            return maxOf(MIN_SPEECH_RMS_THRESHOLD, safe * NOISE_MULTIPLIER)
        }

        /** Converts signed 16-bit PCM shorts into normalized floats in [-1, 1]. */
        fun pcm16ToFloat(src: ShortArray, count: Int, dst: FloatArray) {
            val n = minOf(count.coerceAtLeast(0), src.size, dst.size)
            for (i in 0 until n) {
                dst[i] = (src[i] / 32768.0f).coerceIn(-1f, 1f)
            }
        }
    }

    /** Zero-allocation primitive ring buffer preserving pre-speech audio. */
    class PcmPreRollBuffer(val capacity: Int) {
        private val ring = FloatArray(capacity.coerceAtLeast(1))
        private var writePos = 0
        var size: Int = 0
            private set

        fun push(src: FloatArray, count: Int) {
            val n = count.coerceIn(0, src.size)
            if (n == 0) return
            val cap = ring.size
            val startIdx = if (n > cap) n - cap else 0
            for (i in startIdx until n) {
                ring[writePos] = src[i]
                writePos = (writePos + 1) % cap
            }
            size = minOf(cap, size + (n - startIdx))
        }

        /** Copies buffered samples in chronological order into [dst] starting at [dstOffset]. */
        fun drainInto(dst: FloatArray, dstOffset: Int): Int {
            val count = minOf(size, (dst.size - dstOffset).coerceAtLeast(0))
            if (count <= 0) {
                clear()
                return 0
            }
            val cap = ring.size
            val readStart = (writePos - count + cap) % cap
            val firstPart = minOf(count, cap - readStart)
            System.arraycopy(ring, readStart, dst, dstOffset, firstPart)
            if (firstPart < count) {
                System.arraycopy(ring, 0, dst, dstOffset + firstPart, count - firstPart)
            }
            clear()
            return count
        }

        fun clear() {
            writePos = 0
            size = 0
        }
    }

    private val app = context.applicationContext
    private val homeDir by lazy { LocalEnvironmentManager.getHomeDir(app) }
    private val _amp = MutableStateFlow(0.05f)
    override val latestAmplitude: StateFlow<Float> = _amp.asStateFlow()

    private val running = AtomicBoolean(false)
    @Volatile private var paused = false
    private var captureJob: Job? = null
    private var decodeJob: Job? = null
    private var decodeChannel: Channel<FloatArray>? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var aec: AcousticEchoCanceler? = null
    @Volatile private var ns: NoiseSuppressor? = null
    @Volatile private var agc: android.media.audiofx.AutomaticGainControl? = null

    private var onPartial: (String) -> Unit = {}
    private var onFinal: (String) -> Unit = {}
    private var onError: (String) -> Unit = {}
    @Volatile private var pendingBargeInSeed: FloatArray? = null

    /** Hands over PCM captured during barge-in so the very first interrupted words are decoded. */
    fun seedBargeInAudio(pcm16k: FloatArray) {
        if (pcm16k.isEmpty()) return
        val take = minOf(pcm16k.size, MAX_UTTERANCE_SAMPLES / 2)
        pendingBargeInSeed = if (pcm16k.size == take) pcm16k else pcm16k.copyOfRange(pcm16k.size - take, pcm16k.size)
    }

    @SuppressLint("MissingPermission")
    override fun startTranscriptionSession(
        scope: CoroutineScope,
        cascadeId: String,
        preCursorText: String,
        postCursorText: String,
        onPartialText: (String) -> Unit,
        onFinalText: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        stopInternal()
        this.onPartial = onPartialText
        this.onFinal = onFinalText
        this.onError = onError
        paused = false

        val status = TinyAsrEngine.status(homeDir)
        val resolved = TinyAsrEngine.resolveBackend(status, language())
        val modelFile = TinyAsrEngine.activePackFile(homeDir, resolved)
        if (!status.jniReady || modelFile == null) {
            onError("TinyASR model pack not ready")
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onError("AudioRecord unsupported on this device")
            return
        }

        val hwStart = ai.antigem.data.pro.HardwareControlStore.current()
        val rec = runCatching {
            AudioRecord(
                hwStart.audioSource.androidSource,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, CHUNK_SAMPLES * 6)
            )
        }.getOrNull()

        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec?.release() }
            onError("Microphone unavailable for TinyASR")
            return
        }

        audioRecord = rec
        val sid = rec.audioSessionId
        aec = if (hwStart.aecEnabled && AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(sid)?.apply { enabled = true } }.getOrNull()
        } else null
        ns = if (hwStart.nsEnabled && NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(sid)?.apply { enabled = true } }.getOrNull()
        } else null
        agc = if (hwStart.agcEnabled && android.media.audiofx.AutomaticGainControl.isAvailable()) {
            runCatching { android.media.audiofx.AutomaticGainControl.create(sid)?.apply { enabled = true } }.getOrNull()
        } else null

        val channel = Channel<FloatArray>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        decodeChannel = channel
        running.set(true)

        var lastPartialText = ""
        // Dedicated decode worker so AudioRecord.read() never stalls or drops follow-up syllables.
        decodeJob = scope.launch(Dispatchers.Default) {
            for (pcm in channel) {
                if (!running.get()) break
                val startNs = System.nanoTime()
                val text = TinyAsrJni.transcribePcm(
                    modelFile = modelFile,
                    pcm16k = pcm,
                    nThreads = status.recommendedThreads
                )
                val sttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                ai.antigem.data.pro.AgentTraceStore.record(
                    name = "voice.tinyasr.decode",
                    provider = "tinyasr",
                    sttMs = sttMs,
                    totalMs = sttMs,
                    ok = !text.isNullOrBlank()
                )
                if (!text.isNullOrBlank()) {
                    lastPartialText = text
                    this@TinyAsrTranscriber.onPartial(text)
                    this@TinyAsrTranscriber.onFinal(text)
                }
            }
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            val floatBuf = FloatArray(CHUNK_SAMPLES)
            val utterance = FloatArray(MAX_UTTERANCE_SAMPLES)
            val seed = pendingBargeInSeed
            pendingBargeInSeed = null
            var utteranceLen = 0
            val preRoll = PcmPreRollBuffer(PRE_ROLL_SAMPLES)
            var heardSpeech = false
            if (seed != null && seed.isNotEmpty()) {
                val take = minOf(seed.size, MAX_UTTERANCE_SAMPLES / 2)
                System.arraycopy(seed, seed.size - take, utterance, 0, take)
                utteranceLen = take
                heardSpeech = true
            }
            var silenceMs = 0L
            var noiseFloor = INITIAL_NOISE_FLOOR

            try {
                rec.startRecording()
                while (isActive && running.get()) {
                    if (paused) {
                        kotlinx.coroutines.delay(50)
                        continue
                    }
                    val n = rec.read(shortBuf, 0, CHUNK_SAMPLES)
                    if (n <= 0) continue
                    val hw = ai.antigem.data.pro.HardwareControlStore.current()
                    val rms = ai.antigem.data.pro.AntiproRustCore.pcm16ToFloatGainAndRmsOrNull(shortBuf, floatBuf, n, hw.micGain)
                        ?: run {
                            pcm16ToFloat(shortBuf, n, floatBuf)
                            if (hw.micGain != 1.0f) {
                                val g = hw.micGain.coerceIn(0.5f, 4.0f)
                                for (i in 0 until n) floatBuf[i] = (floatBuf[i] * g).coerceIn(-1f, 1f)
                            }
                            computeRms(floatBuf, n)
                        }
                    _amp.value = (rms * 4.5f).coerceIn(0.05f, 1.0f)

                    val threshold = maxOf(hw.vadThreshold, adaptiveThreshold(noiseFloor))
                    if (rms >= threshold) {
                        if (!heardSpeech) {
                            utteranceLen = preRoll.drainInto(utterance, 0)
                            heardSpeech = true
                        }
                        silenceMs = 0L
                        val room = MAX_UTTERANCE_SAMPLES - utteranceLen
                        val take = minOf(n, room)
                        if (take > 0) {
                            System.arraycopy(floatBuf, 0, utterance, utteranceLen, take)
                            utteranceLen += take
                        }
                    } else if (heardSpeech) {
                        val room = MAX_UTTERANCE_SAMPLES - utteranceLen
                        val take = minOf(n, room)
                        if (take > 0) {
                            System.arraycopy(floatBuf, 0, utterance, utteranceLen, take)
                            utteranceLen += take
                        }
                        silenceMs += (n * 1000L) / SAMPLE_RATE_HZ
                    } else {
                        noiseFloor = updateNoiseFloor(noiseFloor, rms)
                        ai.antigem.data.pro.HardwareControlStore.reportAmbientNoiseFloor(noiseFloor)
                        preRoll.push(floatBuf, n)
                    }

                    val reachedMax = utteranceLen >= MAX_UTTERANCE_SAMPLES
                    val reachedEnd = heardSpeech && silenceMs >= effectiveEndSilenceMs(utteranceLen, lastPartialText)
                    if ((reachedEnd || reachedMax) && utteranceLen >= MIN_UTTERANCE_SAMPLES) {
                        val pcm = utterance.copyOf(utteranceLen)
                        utteranceLen = 0
                        heardSpeech = false
                        silenceMs = 0L
                        lastPartialText = ""
                        preRoll.clear()
                        channel.trySend(pcm)
                    } else if (reachedEnd) {
                        utteranceLen = 0
                        heardSpeech = false
                        silenceMs = 0L
                        lastPartialText = ""
                        preRoll.clear()
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    this@TinyAsrTranscriber.onError(t.message ?: "TinyASR capture error")
                }
            } finally {
                releaseHardware()
            }
        }
    }

    override fun stopTranscriptionSession(onDone: ((String) -> Unit)?) {
        stopInternal()
        onDone?.invoke("")
    }

    override fun cancelTranscriptionSession() {
        stopInternal()
    }

    override fun pauseTranscriptionSession() {
        paused = true
    }

    override fun resumeTranscriptionSession() {
        paused = false
    }

    private fun stopInternal() {
        running.set(false)
        paused = false
        captureJob?.cancel()
        captureJob = null
        decodeChannel?.close()
        decodeChannel = null
        decodeJob?.cancel()
        decodeJob = null
        releaseHardware()
        _amp.value = 0.05f
    }

    private fun releaseHardware() {
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { agc?.release() }
        agc = null
    }
}
