package ai.antigem.data.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SpeechRecognizer-free full-duplex Gemini Live (`BidiGenerateContent`) BYOK WebSocket session.
 *
 * - Streams 16 kHz PCM mono frames directly from [ContinuousMicSession] (zero system beep/blink).
 * - Plays 24 kHz PCM responses via [AudioTrack] using `USAGE_VOICE_COMMUNICATION` (hardware AEC-safe).
 * - Supports `contextWindowCompression` (`slidingWindow`), `sessionResumption` handles,
 *   silent `goAway` reconnect signalling, `interrupted` playback flush, and a bounded send queue
 *   (drops stale frames instead of growing memory on slow mobile networks).
 */
class GeminiLiveSession(
    context: Context,
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val systemPrompt: String = ""
) {
    sealed class ServerEvent {
        data class AudioPcm24k(val pcm: ByteArray) : ServerEvent()
        data class Caption(val text: String) : ServerEvent()
        data class ResumptionHandle(val handle: String) : ServerEvent()
        data object Interrupted : ServerEvent()
        data class GoAway(val timeLeft: String) : ServerEvent()
        data object TurnComplete : ServerEvent()
    }

    private val mic = ContinuousMicSession(context, sampleRateHz = 16_000)
    private val batcher = LowBandwidthPolicy.PcmFrameBatcher(
        sampleRateHz = 16_000,
        batchDurationMs = LowBandwidthPolicy.Profile.SLOW_MOBILE.audioBatchMs
    )
    private val client = OkHttpClient.Builder()
        .connectTimeout(LowBandwidthPolicy.DEFAULT_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(LowBandwidthPolicy.DEFAULT_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(LowBandwidthPolicy.DEFAULT_WS_PING_SEC, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val running = AtomicBoolean(false)
    private val manualStop = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<String>(MAX_SEND_QUEUE)
    private var ws: WebSocket? = null
    private var audioTrack: AudioTrack? = null
    private var senderThread: Thread? = null
    @Volatile private var reconnectAttempt = 0
    @Volatile private var cbCaption: (String) -> Unit = {}
    @Volatile private var cbEvent: (ServerEvent) -> Unit = {}
    @Volatile private var cbError: (String) -> Unit = {}
    @Volatile var lastResumptionHandle: String? = null
        private set

    fun isRunning(): Boolean = running.get()

    fun start(
        onCaption: (String) -> Unit = {},
        onEvent: (ServerEvent) -> Unit = {},
        onError: (String) -> Unit = {}
    ): Boolean {
        if (apiKey.isBlank()) {
            onError("Missing Gemini API key (BYOK)")
            return false
        }
        if (!running.compareAndSet(false, true)) return true
        manualStop.set(false)
        reconnectAttempt = 0
        cbCaption = onCaption
        cbEvent = onEvent
        cbError = onError
        batcher.reset()
        initAudioTrack()
        connectSocket(startMic = true)
        return true
    }

    private fun connectSocket(startMic: Boolean) {
        if (!running.get() || manualStop.get()) return
        val url = "$WS_ENDPOINT?key=$apiKey"
        val req = Request.Builder().url(url).build()

        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                webSocket.send(buildSetupJson(model, systemPrompt, lastResumptionHandle))
                if (senderThread == null || senderThread?.isAlive != true) {
                    startSenderLoop(webSocket)
                }
                if (startMic && !mic.isRunning()) {
                    mic.start(preferSpeaker = true) { samples, count ->
                        val batch = batcher.append(samples, count)
                        if (batch != null) {
                            val pcmBytes = shortsToLittleEndianBytes(batch, batch.size)
                            val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
                            enqueueFrame(buildAudioInputJson(b64))
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                for (ev in parseServerMessage(text)) {
                    when (ev) {
                        is ServerEvent.AudioPcm24k -> playPcm(ev.pcm)
                        is ServerEvent.Caption -> cbCaption(ev.text)
                        is ServerEvent.ResumptionHandle -> lastResumptionHandle = ev.handle
                        ServerEvent.Interrupted -> flushPlayback()
                        is ServerEvent.GoAway -> scheduleReconnect(silent = true)
                        ServerEvent.TurnComplete -> Unit
                    }
                    cbEvent(ev)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (manualStop.get() || !running.get()) return
                if (LowBandwidthPolicy.isRetryableException(t) && reconnectAttempt < MAX_RECONNECT_ATTEMPTS) {
                    scheduleReconnect(silent = true)
                } else {
                    cbError(t.message ?: "Gemini Live connection failed")
                    stop()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (manualStop.get()) {
                    running.set(false)
                } else if (running.get() && reconnectAttempt < MAX_RECONNECT_ATTEMPTS) {
                    scheduleReconnect(silent = true)
                } else {
                    running.set(false)
                }
            }
        })
    }

    private fun scheduleReconnect(silent: Boolean) {
        if (!running.get() || manualStop.get()) return
        val attempt = reconnectAttempt++
        if (attempt >= MAX_RECONNECT_ATTEMPTS) {
            if (!silent) cbError("Connection lost after $MAX_RECONNECT_ATTEMPTS retries")
            stop()
            return
        }
        val delayMs = LowBandwidthPolicy.backoffDelayMs(attempt)
        runCatching { ws?.cancel() }
        ws = null
        Thread({
            runCatching { Thread.sleep(delayMs) }
            if (running.get() && !manualStop.get()) {
                connectSocket(startMic = false)
            }
        }, "antipro-live-reconnect").apply {
            isDaemon = true
            start()
        }
    }

    private fun enqueueFrame(json: String) {
        if (!sendQueue.offer(json)) {
            sendQueue.poll() // drop oldest stale frame under backpressure
            sendQueue.offer(json)
        }
    }

    private fun startSenderLoop(socket: WebSocket) {
        senderThread = Thread({
            while (running.get() && !manualStop.get()) {
                val frame = runCatching { sendQueue.poll(200, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                val activeWs = ws ?: socket
                runCatching { activeWs.send(frame) }
            }
        }, "antipro-live-tx").apply {
            isDaemon = true
            start()
        }
    }

    private fun initAudioTrack() {
        val sampleRate = 24_000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4_096)
        audioTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioRouteController.voicePlaybackAttributes())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        }.getOrNull()
    }

    private fun playPcm(pcm: ByteArray) {
        runCatching { audioTrack?.write(pcm, 0, pcm.size) }
    }

    fun flushPlayback() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    fun stop() {
        manualStop.set(true)
        running.set(false)
        mic.stop()
        batcher.reset()
        senderThread?.interrupt()
        senderThread = null
        sendQueue.clear()
        runCatching { ws?.close(1000, "closed") }
        ws = null
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
    }

    companion object {
        const val WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val DEFAULT_MODEL = "models/gemini-2.0-flash-exp"
        private const val MAX_SEND_QUEUE = 24 // 24 * 160 ms batches = ~3.84 s of slow-network audio buffer
        private const val MAX_RECONNECT_ATTEMPTS = 8

        private fun jsonEsc(s: String): String = buildString(s.length + 2) {
            append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) append(String.format("\\u%04x", ch.code)) else append(ch)
                }
            }
            append('"')
        }

        fun buildSetupJson(
            model: String = DEFAULT_MODEL,
            systemPrompt: String = "",
            resumptionHandle: String? = null
        ): String = buildString {
            append("{\"setup\":{")
            append("\"model\":").append(jsonEsc(model))
            append(",\"generationConfig\":{\"responseModalities\":[\"AUDIO\"]}")
            append(",\"contextWindowCompression\":{\"slidingWindow\":{}}")
            append(",\"sessionResumption\":")
            if (!resumptionHandle.isNullOrBlank()) {
                append("{\"handle\":").append(jsonEsc(resumptionHandle)).append('}')
            } else {
                append("{}")
            }
            if (systemPrompt.isNotBlank()) {
                append(",\"systemInstruction\":{\"parts\":[{\"text\":").append(jsonEsc(systemPrompt)).append("}]}")
            }
            append("}}")
        }

        fun buildAudioInputJson(base64Pcm16k: String): String =
            "{\"realtimeInput\":{\"mediaChunks\":[{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":" +
                jsonEsc(base64Pcm16k) + "}]}}"

        /** Pure-Kotlin parser for key Gemini Live server events (unit-testable on JVM). */
        fun parseServerMessage(rawJson: String): List<ServerEvent> {
            val out = ArrayList<ServerEvent>()
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return out
            root.optJSONObject("sessionResumptionUpdate")?.optString("newHandle")
                ?.takeIf { it.isNotBlank() }
                ?.let { out.add(ServerEvent.ResumptionHandle(it)) }
            root.optJSONObject("goAway")?.let {
                out.add(ServerEvent.GoAway(it.optString("timeLeft", "soon")))
            }
            val sc = root.optJSONObject("serverContent") ?: return out
            if (sc.optBoolean("interrupted", false)) out.add(ServerEvent.Interrupted)
            if (sc.optBoolean("turnComplete", false)) out.add(ServerEvent.TurnComplete)
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    val t = p.optString("text")
                    if (t.isNotBlank()) out.add(ServerEvent.Caption(t))
                    val inline = p.optJSONObject("inlineData")
                    if (inline != null && inline.optString("mimeType").startsWith("audio/pcm")) {
                        val b64 = inline.optString("data")
                        if (b64.isNotBlank()) {
                            runCatching { Base64.decode(b64, Base64.DEFAULT) }
                                .getOrNull()?.let { out.add(ServerEvent.AudioPcm24k(it)) }
                        }
                    }
                }
            }
            return out
        }

        private fun shortsToLittleEndianBytes(samples: ShortArray, count: Int): ByteArray {
            val n = count.coerceAtMost(samples.size)
            val out = ByteArray(n * 2)
            for (i in 0 until n) {
                val v = samples[i].toInt()
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}
