package ai.antigem.data.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Single continuous zero-beep microphone capture session (`VOICE_COMMUNICATION`, 16 kHz PCM mono).
 * - Never stops/restarts `SpeechRecognizer`, eliminating Android's mic beep & blinking indicator.
 * - Mute = software zero-gain (session stays alive for instant unmute).
 * - Lightweight RMS energy VAD gate skips pure silence frames to save Live API tokens/bandwidth.
 * - Integrates with [AudioRouteController] for Moto G54 5G loudspeaker routing + AEC/NS/AGC.
 */
class ContinuousMicSession(
    context: Context,
    private val sampleRateHz: Int = 16_000,
    private val vadThresholdRms: Double = 320.0
) {
    private val routeController = AudioRouteController(context)
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var captureThread: Thread? = null

    fun isRunning(): Boolean = running.get()
    fun isMuted(): Boolean = muted.get()
    fun setMuted(mute: Boolean) { muted.set(mute) }

    @SuppressLint("MissingPermission")
    fun start(preferSpeaker: Boolean = true, onSpeechFrame: (ShortArray, Int) -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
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
                sampleRateHz,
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

        captureThread = Thread({
            val buf = ShortArray((sampleRateHz / 50).coerceAtLeast(320)) // 20 ms frame
            while (running.get()) {
                val read = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                if (read <= 0) continue
                if (muted.get()) continue
                if (computeRms(buf, read) >= vadThresholdRms) {
                    onSpeechFrame(buf.copyOf(read), read)
                }
            }
        }, "antipro-continuous-mic").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        running.set(false)
        captureThread?.interrupt()
        captureThread = null
        val rec = recorder
        recorder = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        routeController.release()
    }

    companion object {
        /** Computes RMS energy of PCM16 frame (used for silence gating / barge-in VAD). */
        fun computeRms(samples: ShortArray, count: Int = samples.size): Double {
            if (count <= 0) return 0.0
            var sum = 0.0
            val n = count.coerceAtMost(samples.size)
            for (i in 0 until n) {
                val s = samples[i].toDouble()
                sum += s * s
            }
            return sqrt(sum / n)
        }
    }
}
