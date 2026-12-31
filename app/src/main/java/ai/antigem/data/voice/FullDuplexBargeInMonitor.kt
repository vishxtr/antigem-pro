package ai.antigem.data.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real-time full-duplex barge-in monitor (Meta Aura / Gemini Live style).
 *
 * Runs a single `AudioRecord(VOICE_COMMUNICATION, 16 kHz)` session with hardware
 * AEC/NS/AGC **while Jarvis is speaking**, so the user can interrupt mid-sentence
 * with zero beep and zero mic-restart delay.
 *
 * False-trigger protection:
 * - Initial speaker-echo guard window (`echoGuardMs = 350 ms`) ignores TTS start bursts.
 * - Requires `requiredSpeechFrames` consecutive 20 ms frames above `thresholdRms`
 *   (default: 6 frames = 120 ms) so short coughs/clicks/pops never cut Jarvis off.
 * - Fires `onBargeIn()` at most once per speaking turn (re-armed on next `start`).
 */
class FullDuplexBargeInMonitor(
    private val context: Context,
    private val thresholdRms: Double = DEFAULT_THRESHOLD_RMS,
    private val requiredSpeechFrames: Int = DEFAULT_REQUIRED_FRAMES,
    private val echoGuardMs: Long = DEFAULT_ECHO_GUARD_MS
) {
    private val routeController = AudioRouteController(context)
    private val running = AtomicBoolean(false)
    private val fired = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val detector = BargeInDetector(thresholdRms, requiredSpeechFrames, echoGuardMs)

    fun isRunning(): Boolean = running.get()

    fun start(preferSpeaker: Boolean = true, onBargeIn: () -> Unit): Boolean =
        startWithPreRoll(preferSpeaker) { _ -> onBargeIn() }

    @android.annotation.SuppressLint("MissingPermission")
    fun startWithPreRoll(preferSpeaker: Boolean = true, onBargeIn: (FloatArray) -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) return true
        fired.set(false)
        detector.reset(android.os.SystemClock.elapsedRealtime())

        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            running.set(false)
            return false
        }
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull()
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec?.release() }
            running.set(false)
            return false
        }

        recorder = rec
        routeController.activate(preferSpeaker = preferSpeaker)
        routeController.attachEffects(rec.audioSessionId)
        runCatching { rec.startRecording() }

        thread = Thread({
            var triggered = false
            // 600 ms ring buffer @ 16 kHz preserves the exact first words spoken during barge-in.
            val preRollCap = 9_600
            val preRoll = ShortArray(preRollCap)
            var preWrite = 0
            var preSize = 0
            var handoffPcm = FloatArray(0)
            try {
                val buf = ShortArray(320) // 20 ms @ 16 kHz
                while (running.get() && !fired.get()) {
                    val n = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                    if (n <= 0) continue
                    // Push into primitive pre-roll ring buffer (zero heap allocation).
                    val startIdx = if (n > preRollCap) n - preRollCap else 0
                    for (i in startIdx until n) {
                        preRoll[preWrite] = buf[i]
                        preWrite = (preWrite + 1) % preRollCap
                    }
                    preSize = minOf(preRollCap, preSize + (n - startIdx))

                    val packed = ai.antigem.data.pro.AntiproRustCore.computePcmRmsZcrOrNull(buf, n)
                    val rms: Double
                    val zcr: Double
                    if (packed != null) {
                        rms = java.lang.Float.intBitsToFloat((packed and 0xFFFFFFFFL).toInt()).toDouble()
                        zcr = java.lang.Float.intBitsToFloat((packed ushr 32).toInt()).toDouble()
                    } else {
                        rms = ContinuousMicSession.computeRms(buf, n)
                        zcr = computeZcr(buf, n)
                    }
                    if (detector.onFrame(rms, android.os.SystemClock.elapsedRealtime(), zcr)) {
                        if (fired.compareAndSet(false, true)) {
                            running.set(false)
                            triggered = true
                            handoffPcm = FloatArray(preSize)
                            val readStart = (preWrite - preSize + preRollCap) % preRollCap
                            for (i in 0 until preSize) {
                                val s = preRoll[(readStart + i) % preRollCap]
                                handoffPcm[i] = (s / 32768.0f).coerceIn(-1f, 1f)
                            }
                        }
                        break
                    }
                }
            } finally {
                // Always release mic & communication mode BEFORE handing control back to STT!
                releaseRecorder()
            }
            if (triggered) {
                onBargeIn(handoffPcm)
            }
        }, "antipro-barge-in").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun releaseRecorder() {
        val rec = synchronized(this) {
            running.set(false)
            val r = recorder
            recorder = null
            r
        }
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        routeController.release()
    }

    fun stop() {
        running.set(false)
        val t = synchronized(this) {
            val prev = thread
            thread = null
            prev
        }
        t?.interrupt()
        releaseRecorder()
    }

    /**
     * Pure-Kotlin state machine so echo guard, adaptive noise floor, speech-band ZCR
     * discrimination, consecutive-frame confirmation, and single-fire semantics are
     * 100% unit-testable without Android hardware.
     */
    class BargeInDetector(
        private val thresholdRms: Double = DEFAULT_THRESHOLD_RMS,
        private val requiredSpeechFrames: Int = DEFAULT_REQUIRED_FRAMES,
        private val echoGuardMs: Long = DEFAULT_ECHO_GUARD_MS,
        private val noiseFloorMultiplier: Double = DEFAULT_NOISE_MULTIPLIER,
        private val echoBoostMs: Long = DEFAULT_ECHO_BOOST_MS,
        private val echoBoostMultiplier: Double = DEFAULT_ECHO_BOOST_MULTIPLIER
    ) {
        private var startedAtMs: Long = 0L
        private var consecutiveLoud: Int = 0
        private var triggered: Boolean = false
        private var noiseFloorRms: Double = 0.0
        private var floorSamples: Int = 0

        fun currentNoiseFloorRms(): Double = noiseFloorRms

        fun reset(nowMs: Long) {
            startedAtMs = nowMs
            consecutiveLoud = 0
            triggered = false
            noiseFloorRms = 0.0
            floorSamples = 0
        }

        /**
         * @param zcr Zero-crossing rate in `[0.0, 1.0]`. Pass `null` to skip ZCR gating
         *            (preserves backward compatibility with RMS-only callers/tests).
         */
        fun onFrame(rms: Double, nowMs: Long, zcr: Double? = null): Boolean {
            if (triggered) return false
            val elapsedMs = (nowMs - startedAtMs).coerceAtLeast(0L)
            if (elapsedMs < echoGuardMs) {
                consecutiveLoud = 0
                return false
            }

            val hw = ai.antigem.data.pro.HardwareControlStore.current()
            val effThreshold = if (thresholdRms == DEFAULT_THRESHOLD_RMS) hw.bargeInThresholdRms else thresholdRms
            val effBoostMult = if (echoBoostMultiplier == DEFAULT_ECHO_BOOST_MULTIPLIER) hw.echoBoostMultiplier else echoBoostMultiplier
            val baseThreshold = if (floorSamples >= 5) {
                maxOf(effThreshold, noiseFloorRms * noiseFloorMultiplier)
            } else {
                effThreshold
            }
            val boostElapsed = elapsedMs - echoGuardMs
            val boostFactor = if (echoBoostMs > 0L && boostElapsed < echoBoostMs) {
                val frac = 1.0 - (boostElapsed.toDouble() / echoBoostMs.toDouble())
                1.0 + (effBoostMult - 1.0) * frac.coerceIn(0.0, 1.0)
            } else {
                1.0
            }
            val dynamicThreshold = baseThreshold * boostFactor

            val speechBandOk = zcr == null || zcr in MIN_SPEECH_ZCR..MAX_SPEECH_ZCR
            val isSpeech = rms >= dynamicThreshold && speechBandOk

            if (isSpeech) {
                consecutiveLoud++
                if (consecutiveLoud >= requiredSpeechFrames) {
                    triggered = true
                    return true
                }
            } else {
                consecutiveLoud = 0
                // Slowly track ambient noise floor (fans/traffic/silence) on non-speech frames.
                // On ZCR-rejected non-speech noise (fans), cap sample so brief loud hiss bursts
                // cannot poison the floor and swallow real user speech right afterwards.
                val allowFloorUpdate = rms < dynamicThreshold * 0.85 || (!speechBandOk && rms <= thresholdRms * 1.25)
                if (allowFloorUpdate) {
                    val sample = if (!speechBandOk) rms.coerceAtMost(thresholdRms * 1.25) else rms
                    noiseFloorRms = if (floorSamples == 0) sample else (noiseFloorRms * 0.90) + (sample * 0.10)
                    floorSamples++
                }
            }
            return false
        }
    }

    /**
     * Lightweight pause/end-of-turn detector. Uses a slightly longer silence window
     * when the partial transcript ends mid-thought (trailing comma, conjunction, ellipsis,
     * EN + Hinglish) so thinking pauses don't prematurely cut off the user.
     */
    class TurnEndDetector(
        private val baseSilenceMs: Long = 650L,
        private val incompleteSilenceMs: Long = 1_350L
    ) {
        private val incompletePunctuation = listOf(",", "...", "…")
        private val incompleteWords = setOf(
            "and", "but", "or", "because", "so", "if", "when", "while", "with", "for", "to",
            "aur", "lekin", "kyunki", "kyuki", "toh", "ki", "ya", "matlab", "phir", "fir", "agar", "jab", "yaani"
        )

        fun isIncomplete(partialTranscript: String): Boolean {
            val clean = partialTranscript.trim().lowercase()
            if (clean.isEmpty()) return false
            if (incompletePunctuation.any { clean.endsWith(it) }) return true
            val lastWord = Regex("""[\p{L}0-9']+""").findAll(clean).lastOrNull()?.value ?: return false
            return lastWord in incompleteWords
        }

        fun requiredSilenceMs(partialTranscript: String, baseOverrideMs: Long? = null): Long {
            val base = (baseOverrideMs ?: baseSilenceMs).coerceAtLeast(100L)
            val incompleteMin = maxOf(incompleteSilenceMs, (base * 18L) / 10L)
            return if (isIncomplete(partialTranscript)) incompleteMin else base
        }

        fun shouldFinalize(partialTranscript: String, silenceDurationMs: Long): Boolean =
            silenceDurationMs >= requiredSilenceMs(partialTranscript)
    }

    companion object {
        private const val PREFS = "antipro_voice_prefs"
        private const val KEY_BARGE_IN = "full_duplex_barge_in"
        const val DEFAULT_THRESHOLD_RMS = 1150.0
        const val DEFAULT_REQUIRED_FRAMES = 7 // 7 * 20 ms = 140 ms sustained speech
        const val DEFAULT_ECHO_GUARD_MS = 350L
        const val DEFAULT_ECHO_BOOST_MS = 1_200L
        const val DEFAULT_ECHO_BOOST_MULTIPLIER = 1.30
        const val DEFAULT_NOISE_MULTIPLIER = 2.6
        const val MIN_SPEECH_ZCR = 0.02
        const val MAX_SPEECH_ZCR = 0.38
        private const val ZCR_DEADZONE = 4

        /** Zero-crossing rate in `[0.0, 1.0]` with ±4 hysteresis deadzone to reject DC-offset noise. */
        fun computeZcr(samples: ShortArray, count: Int): Double {
            if (count <= 1) return 0.0
            val limit = count.coerceAtMost(samples.size)
            var crossings = 0
            var prevSign = 0 // -1 negative, 0 inside deadzone, +1 positive
            for (i in 0 until limit) {
                val s = samples[i].toInt()
                val curSign = when {
                    s > ZCR_DEADZONE -> 1
                    s < -ZCR_DEADZONE -> -1
                    else -> prevSign
                }
                if (prevSign != 0 && curSign != prevSign) {
                    crossings++
                }
                prevSign = curSign
            }
            return crossings.toDouble() / (limit - 1).toDouble()
        }

        /** Global toggle (default ON) for full-duplex continuous talk barge-in. */
        @Volatile var enabled: Boolean = true

        fun init(context: Context) {
            enabled = runCatching {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(KEY_BARGE_IN, true)
            }.getOrDefault(true)
        }

        fun setEnabled(context: Context, on: Boolean) {
            enabled = on
            runCatching {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_BARGE_IN, on).apply()
            }
        }
    }
}
