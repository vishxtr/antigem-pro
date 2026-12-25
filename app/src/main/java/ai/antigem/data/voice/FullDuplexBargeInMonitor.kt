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

    @android.annotation.SuppressLint("MissingPermission")
    fun start(preferSpeaker: Boolean = true, onBargeIn: () -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) return true
        fired.set(false)
        detector.reset(System.currentTimeMillis())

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
            try {
                val buf = ShortArray(320) // 20 ms @ 16 kHz
                while (running.get() && !fired.get()) {
                    val n = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                    if (n <= 0) continue
                    val rms = ContinuousMicSession.computeRms(buf, n)
                    if (detector.onFrame(rms, System.currentTimeMillis())) {
                        if (fired.compareAndSet(false, true)) {
                            running.set(false)
                            triggered = true
                        }
                        break
                    }
                }
            } finally {
                // Always release mic & communication mode BEFORE handing control back to SpeechRecognizer!
                releaseRecorder()
            }
            if (triggered) {
                onBargeIn()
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
     * Pure-Kotlin state machine so echo guard, consecutive-frame confirmation,
     * and single-fire semantics are 100% unit-testable without Android hardware.
     */
    class BargeInDetector(
        private val thresholdRms: Double = DEFAULT_THRESHOLD_RMS,
        private val requiredSpeechFrames: Int = DEFAULT_REQUIRED_FRAMES,
        private val echoGuardMs: Long = DEFAULT_ECHO_GUARD_MS
    ) {
        private var startedAtMs: Long = 0L
        private var consecutiveLoud: Int = 0
        private var triggered: Boolean = false

        fun reset(nowMs: Long) {
            startedAtMs = nowMs
            consecutiveLoud = 0
            triggered = false
        }

        fun onFrame(rms: Double, nowMs: Long): Boolean {
            if (triggered) return false
            if (nowMs - startedAtMs < echoGuardMs) {
                consecutiveLoud = 0
                return false
            }
            if (rms >= thresholdRms) {
                consecutiveLoud++
                if (consecutiveLoud >= requiredSpeechFrames) {
                    triggered = true
                    return true
                }
            } else {
                consecutiveLoud = 0
            }
            return false
        }
    }

    companion object {
        private const val PREFS = "antipro_voice_prefs"
        private const val KEY_BARGE_IN = "full_duplex_barge_in"
        const val DEFAULT_THRESHOLD_RMS = 1150.0
        const val DEFAULT_REQUIRED_FRAMES = 7 // 7 * 20 ms = 140 ms sustained speech
        const val DEFAULT_ECHO_GUARD_MS = 350L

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
