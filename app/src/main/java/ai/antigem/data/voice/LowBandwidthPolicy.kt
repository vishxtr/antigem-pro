package ai.antigem.data.voice

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.math.min

/**
 * Adaptive low-bandwidth networking & audio-batching policy.
 * Keeps Gemini Live, Whisper/Groq STT, and voice history reliable even on
 * congested 2G/3G/edge mobile connections with high latency and packet drops.
 */
object LowBandwidthPolicy {

    enum class Profile(
        val audioBatchMs: Int,
        val connectTimeoutSec: Long,
        val writeTimeoutSec: Long,
        val readTimeoutSec: Long,
        val wsPingSec: Long,
        val maxRetries: Int
    ) {
        FAST_WIFI(audioBatchMs = 100, connectTimeoutSec = 15, writeTimeoutSec = 25, readTimeoutSec = 45, wsPingSec = 30, maxRetries = 2),
        SLOW_MOBILE(audioBatchMs = 160, connectTimeoutSec = 30, writeTimeoutSec = 45, readTimeoutSec = 60, wsPingSec = 45, maxRetries = 3),
        CRITICAL_LOW(audioBatchMs = 240, connectTimeoutSec = 40, writeTimeoutSec = 60, readTimeoutSec = 90, wsPingSec = 60, maxRetries = 5)
    }

    const val DEFAULT_CONNECT_TIMEOUT_SEC = 30L
    const val DEFAULT_WRITE_TIMEOUT_SEC = 45L
    const val DEFAULT_READ_TIMEOUT_SEC = 60L
    const val DEFAULT_WS_PING_SEC = 45L
    const val MAX_RECONNECT_BACKOFF_MS = 15_000L

    /** Capped, overflow-safe exponential backoff (`1s → 2s → 4s → 8s → 15s`). */
    fun backoffDelayMs(attempt: Int, baseMs: Long = 1_000L, maxMs: Long = MAX_RECONNECT_BACKOFF_MS): Long {
        val safeMax = maxMs.coerceAtLeast(0L)
        if (safeMax == 0L) return 0L
        val safeBase = baseMs.coerceAtLeast(1L)
        if (safeBase >= safeMax) return safeMax
        val safeAttempt = attempt.coerceIn(0, 30)
        val shift = 1L shl safeAttempt
        return if (safeBase > safeMax / shift) safeMax else safeBase * shift
    }

    fun isRetryableHttpCode(code: Int): Boolean =
        code == 408 || code == 425 || code == 429 || code in 500..599

    fun isRetryableException(t: Throwable): Boolean =
        t is SocketTimeoutException ||
            t is ConnectException ||
            t is UnknownHostException ||
            t is EOFException ||
            t is SocketException ||
            t is IOException

    /**
     * Pure-Kotlin PCM16 frame batcher.
     * Instead of sending 50 tiny 20 ms JSON/base64 WebSocket frames per second (which chokes
     * slow mobile links with framing/TLS overhead), batches samples into 160–240 ms chunks
     * (`6–12×` fewer WebSocket frames/sec) and turns a 24-slot send queue into ~3.8–5.7 s
     * of resilient speech buffering.
     */
    class PcmFrameBatcher(
        sampleRateHz: Int = 16_000,
        batchDurationMs: Int = Profile.SLOW_MOBILE.audioBatchMs
    ) {
        val targetSamples: Int = ((sampleRateHz * batchDurationMs) / 1_000).coerceAtLeast(320)
        private var buffer = ShortArray(targetSamples)
        private var filled = 0

        /** Appends [count] samples and returns a full batch when ready (otherwise `null`). */
        fun append(samples: ShortArray, count: Int): ShortArray? {
            if (count <= 0) return null
            val limit = count.coerceAtMost(samples.size)
            var out: ShortArray? = null
            var offset = 0
            while (offset < limit) {
                val space = targetSamples - filled
                val take = min(space, limit - offset)
                System.arraycopy(samples, offset, buffer, filled, take)
                filled += take
                offset += take
                if (filled >= targetSamples) {
                    out = buffer
                    buffer = ShortArray(targetSamples)
                    filled = 0
                }
            }
            return out
        }

        /** Flushes any remaining buffered samples (e.g., on mute/stop). */
        fun flush(): ShortArray? {
            if (filled <= 0) return null
            val out = buffer.copyOf(filled)
            filled = 0
            return out
        }

        fun reset() {
            filled = 0
        }
    }
}
