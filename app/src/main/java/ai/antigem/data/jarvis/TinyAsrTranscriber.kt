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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Offline, zero-beep live microphone [SpeechTranscriber] powered by Telegram TinyASR
 * (`libtinyasr_jni.so`, Apache-2.0, ARM64 NEON/dotprod/i8mm).
 *
 * Captures 16 kHz mono PCM via [AudioRecord] with optional hardware [AcousticEchoCanceler]
 * and [NoiseSuppressor], detects end-of-utterance via lightweight RMS silence gating,
 * and decodes locally via [TinyAsrJni.transcribePcm] without network stalls or earcon chimes.
 */
class TinyAsrTranscriber(
    context: Context,
    private val language: () -> String
) : SpeechTranscriber {

    companion object {
        const val SAMPLE_RATE_HZ = TinyAsrEngine.SAMPLE_RATE_HZ
        private const val CHUNK_SAMPLES = 1_600 // 100 ms @ 16 kHz
        private const val SPEECH_RMS_THRESHOLD = 0.018f
        private const val END_SILENCE_MS = 950L
        private const val MIN_UTTERANCE_SAMPLES = SAMPLE_RATE_HZ / 3 // ~333 ms
        private const val MAX_UTTERANCE_SAMPLES = SAMPLE_RATE_HZ * 25 // 25 s bounded RAM

        /** Pure-Kotlin RMS helper for unit testing and VAD gating. */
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

        /** Converts signed 16-bit PCM shorts into normalized floats in [-1, 1]. */
        fun pcm16ToFloat(src: ShortArray, count: Int, dst: FloatArray) {
            val n = minOf(count.coerceAtLeast(0), src.size, dst.size)
            for (i in 0 until n) {
                dst[i] = (src[i] / 32768.0f).coerceIn(-1f, 1f)
            }
        }
    }

    private val app = context.applicationContext
    private val homeDir by lazy { LocalEnvironmentManager.getHomeDir(app) }
    private val _amp = MutableStateFlow(0.05f)
    override val latestAmplitude: StateFlow<Float> = _amp.asStateFlow()

    private val running = AtomicBoolean(false)
    @Volatile private var paused = false
    private var captureJob: Job? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var aec: AcousticEchoCanceler? = null
    @Volatile private var ns: NoiseSuppressor? = null

    private var onPartial: (String) -> Unit = {}
    private var onFinal: (String) -> Unit = {}
    private var onError: (String) -> Unit = {}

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

        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, CHUNK_SAMPLES * 4)
            )
        }.getOrNull()

        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec?.release() }
            onError("Microphone unavailable for TinyASR")
            return
        }

        audioRecord = rec
        val sid = rec.audioSessionId
        aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.apply { enabled = true } else null
        }.getOrNull()
        ns = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.apply { enabled = true } else null
        }.getOrNull()

        running.set(true)
        captureJob = scope.launch(Dispatchers.IO) {
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            val floatBuf = FloatArray(CHUNK_SAMPLES)
            val utterance = ArrayList<Float>(SAMPLE_RATE_HZ * 4)
            var heardSpeech = false
            var silenceMs = 0L

            try {
                rec.startRecording()
                while (isActive && running.get()) {
                    if (paused) {
                        kotlinx.coroutines.delay(80)
                        continue
                    }
                    val n = rec.read(shortBuf, 0, CHUNK_SAMPLES)
                    if (n <= 0) continue
                    pcm16ToFloat(shortBuf, n, floatBuf)
                    val rms = computeRms(floatBuf, n)
                    _amp.value = (rms * 4.5f).coerceIn(0.05f, 1.0f)

                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        heardSpeech = true
                        silenceMs = 0L
                        val room = MAX_UTTERANCE_SAMPLES - utterance.size
                        val take = minOf(n, room)
                        for (i in 0 until take) utterance.add(floatBuf[i])
                    } else if (heardSpeech) {
                        val room = MAX_UTTERANCE_SAMPLES - utterance.size
                        val take = minOf(n, room)
                        for (i in 0 until take) utterance.add(floatBuf[i])
                        silenceMs += (n * 1000L) / SAMPLE_RATE_HZ
                    }

                    val reachedMax = utterance.size >= MAX_UTTERANCE_SAMPLES
                    val reachedEnd = heardSpeech && silenceMs >= END_SILENCE_MS
                    if ((reachedEnd || reachedMax) && utterance.size >= MIN_UTTERANCE_SAMPLES) {
                        val pcm = utterance.toFloatArray()
                        utterance.clear()
                        heardSpeech = false
                        silenceMs = 0L
                        val text = TinyAsrJni.transcribePcm(
                            modelFile = modelFile,
                            pcm16k = pcm,
                            nThreads = status.recommendedThreads
                        )
                        if (!text.isNullOrBlank()) {
                            this@TinyAsrTranscriber.onPartial(text)
                            this@TinyAsrTranscriber.onFinal(text)
                        }
                    } else if (reachedEnd) {
                        utterance.clear()
                        heardSpeech = false
                        silenceMs = 0L
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    this@TinyAsrTranscriber.onError(t.message ?: "TinyASR capture error")
                }
            } finally {
                releaseAudio()
            }
        }
    }

    override fun pauseTranscriptionSession() {
        paused = true
        _amp.value = 0.05f
    }

    override fun resumeTranscriptionSession() {
        paused = false
    }

    override fun stopTranscriptionSession(onDone: ((String) -> Unit)?) {
        stopInternal()
        onDone?.invoke("")
    }

    override fun cancelTranscriptionSession() {
        stopInternal()
    }

    private fun stopInternal() {
        running.set(false)
        paused = false
        captureJob?.cancel()
        captureJob = null
        releaseAudio()
        _amp.value = 0.05f
    }

    private fun releaseAudio() {
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
    }
}
