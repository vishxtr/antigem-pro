package ai.antigem.data.audio.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Give the player a single clip without creating a named audio file. */
private class MemoryAudio(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize() = bytes.size.toLong()
    override fun close() = Unit
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= bytes.size) return -1
        val count = minOf(size, bytes.size - position.toInt())
        bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
        return count
    }
}

internal class PlaybackControls(speed: Float) {
    val paused = MutableStateFlow(false)
    @Volatile var speed = speed
}

internal data class Pcm16WavHeader(
    val sampleRate: Int,
    val channels: Int,
    val dataOffset: Int,
    val dataLength: Int
) {
    val bytesPerSampleFrame: Int get() = channels * 2
    val durationMs: Int
        get() = if (sampleRate > 0 && bytesPerSampleFrame > 0) {
            ((dataLength.toLong() * 1000L) / (sampleRate.toLong() * bytesPerSampleFrame)).toInt()
        } else 0
}

/**
 * Parses a RIFF/WAVE PCM16 header (handling extra `JUNK`/`LIST`/`fact` subchunks before `data`).
 * Returns null for non-PCM, compressed, multi-bit, truncated, or malformed inputs.
 */
internal fun parsePcm16WavHeader(bytes: ByteArray): Pcm16WavHeader? {
    if (bytes.size < 44) return null
    if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
        bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
        bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
        bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()
    ) return null

    fun u16(off: Int): Int =
        (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)

    fun i32(off: Int): Int =
        (bytes[off].toInt() and 0xFF) or
            ((bytes[off + 1].toInt() and 0xFF) shl 8) or
            ((bytes[off + 2].toInt() and 0xFF) shl 16) or
            ((bytes[off + 3].toInt() and 0xFF) shl 24)

    var audioFormat = -1
    var channels = 0
    var sampleRate = 0
    var bitsPerSample = 0
    var dataOffset = -1
    var dataLength = 0

    var offset = 12
    while (offset + 8 <= bytes.size) {
        val c0 = bytes[offset].toInt().toChar()
        val c1 = bytes[offset + 1].toInt().toChar()
        val c2 = bytes[offset + 2].toInt().toChar()
        val c3 = bytes[offset + 3].toInt().toChar()
        val chunkSize = i32(offset + 4)
        if (chunkSize < 0) return null
        val payload = offset + 8
        if (c0 == 'f' && c1 == 'm' && c2 == 't' && c3 == ' ') {
            if (chunkSize < 16 || payload + 16 > bytes.size) return null
            audioFormat = u16(payload)
            channels = u16(payload + 2)
            sampleRate = i32(payload + 4)
            bitsPerSample = u16(payload + 14)
        } else if (c0 == 'd' && c1 == 'a' && c2 == 't' && c3 == 'a') {
            dataOffset = payload
            dataLength = minOf(chunkSize, bytes.size - payload)
            break
        }
        val padded = chunkSize.toLong() + (chunkSize and 1)
        val next = payload.toLong() + padded
        if (next > bytes.size.toLong() || next <= offset.toLong()) break
        offset = next.toInt()
    }

    if (audioFormat != 1 || bitsPerSample != 16) return null
    if (channels !in 1..2 || sampleRate !in 8_000..96_000) return null
    if (dataOffset < 0 || dataLength <= 0) return null
    val alignedLen = dataLength - (dataLength % (channels * 2))
    if (alignedLen <= 0) return null
    return Pcm16WavHeader(sampleRate, channels, dataOffset, alignedLen)
}

private suspend fun playPcm16WavWithAudioTrack(
    bytes: ByteArray,
    header: Pcm16WavHeader,
    controls: PlaybackControls,
    usage: Int,
    onPosition: (position: Int, duration: Int) -> Unit
): Boolean = withContext(Dispatchers.IO) {
    val channelMask = if (header.channels == 2) {
        android.media.AudioFormat.CHANNEL_OUT_STEREO
    } else {
        android.media.AudioFormat.CHANNEL_OUT_MONO
    }
    val minBuf = android.media.AudioTrack.getMinBufferSize(
        header.sampleRate,
        channelMask,
        android.media.AudioFormat.ENCODING_PCM_16BIT
    )
    if (minBuf <= 0) return@withContext false

    val track = runCatching {
        android.media.AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(header.sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 4096))
            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            .build()
    }.getOrNull() ?: return@withContext false

    if (track.state != android.media.AudioTrack.STATE_INITIALIZED) {
        runCatching { track.release() }.let { }
        return@withContext false
    }

    val durationMs = header.durationMs
    val bytesPerSec = header.sampleRate.toLong() * header.bytesPerSampleFrame
    var speed = controls.speed.coerceIn(0.5f, 2.0f)
    var written = 0
    val chunkBytes = maxOf(2048, header.bytesPerSampleFrame * 512)
    try {
        if (speed != 1f) {
            runCatching {
                track.playbackParams = track.playbackParams.setSpeed(speed)
            }.let { }
        }
        track.play()
        while (written < header.dataLength) {
            ensureActive()
            if (controls.paused.value) {
                runCatching { track.pause() }.let { }
                controls.paused.first { !it }
                ensureActive()
                runCatching { track.play() }.let { }
            }
            val nextSpeed = controls.speed.coerceIn(0.5f, 2.0f)
            if (nextSpeed != speed) {
                speed = nextSpeed
                runCatching {
                    track.playbackParams = track.playbackParams.setSpeed(speed)
                }.let { }
            }
            val n = minOf(chunkBytes, header.dataLength - written)
            val wrote = track.write(bytes, header.dataOffset + written, n, android.media.AudioTrack.WRITE_BLOCKING)
            if (wrote <= 0) return@withContext false
            written += wrote
            val posMs = ((written.toLong() * 1000L) / bytesPerSec).toInt().coerceIn(0, durationMs)
            onPosition(posMs, durationMs)
        }
        onPosition(durationMs, durationMs)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    } finally {
        runCatching { track.stop() }.let { }
        runCatching { track.release() }.let { }
    }
}

internal suspend fun playSpeechAudio(
    bytes: ByteArray,
    controls: PlaybackControls = PlaybackControls(1f),
    usage: Int = AudioAttributes.USAGE_MEDIA,
    onPosition: (position: Int, duration: Int) -> Unit = { _, _ -> }
) {
    // Fast path: stream PCM16 WAV directly into AudioTrack (skips MediaPlayer prepareAsync + 100ms poll).
    val wavHeader = parsePcm16WavHeader(bytes)
    if (wavHeader != null && playPcm16WavWithAudioTrack(bytes, wavHeader, controls, usage, onPosition)) {
        return
    }
    withContext(Dispatchers.Main.immediate) {
        val player = MediaPlayer()
        val ready = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        try {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            player.setOnPreparedListener { ready.complete(Unit) }
            player.setOnCompletionListener { done.complete(Unit) }
            player.setOnErrorListener { _, _, _ ->
                val failure = SpeechFailure(SpeechProblem.AUDIO)
                ready.completeExceptionally(failure)
                done.completeExceptionally(failure)
                true
            }
            player.setDataSource(MemoryAudio(bytes))
            player.prepareAsync()
            withTimeoutOrNull(15_000) { ready.await() } ?: throw SpeechFailure(SpeechProblem.AUDIO)
            var started = false
            var speed = 1f
            val duration = player.duration
            var lastPosition = -1
            var stalled = 0
            while (!done.isCompleted) {
                ensureActive()
                if (controls.paused.value) {
                    if (started) player.pause()
                    started = false
                    controls.paused.first { !it }
                    continue
                }
                if (speed != controls.speed) {
                    speed = controls.speed
                    player.playbackParams = player.playbackParams.setSpeed(speed)
                }
                if (!started) {
                    player.start()
                    started = true
                }
                val position = player.currentPosition
                if (lastPosition == position) stalled++ else stalled = 0
                if (stalled > 100) throw SpeechFailure(SpeechProblem.AUDIO)
                lastPosition = position
                onPosition(position, duration)
                withTimeoutOrNull(100) { done.await() }
            }
            done.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw SpeechFailure(SpeechProblem.AUDIO)
        } finally {
            player.release()
        }
    }
}

/** Bind only for the lifetime of an explicit Settings action. Never start Jarvis for a voice test. */
private suspend fun <T> withDevice(context: Context, block: suspend (TextToSpeech) -> T): T =
    withContext(Dispatchers.Main.immediate) {
        val ready = CompletableDeferred<Boolean>()
        val engine = TextToSpeech(context.applicationContext) { ready.complete(it == TextToSpeech.SUCCESS) }
        try {
            if (withTimeoutOrNull(10_000) { ready.await() } != true) throw SpeechFailure(SpeechProblem.DEVICE)
            withContext(Dispatchers.IO) { block(engine) }
        } finally {
            engine.shutdown()
        }
    }

internal suspend fun deviceVoices(context: Context): List<SpeechVoice> = withDevice(context) { engine ->
    engine.voices.orEmpty().map {
        SpeechVoice(it.name, "${it.locale.displayName} · ${it.name}", it.locale.toLanguageTag())
    }.sortedBy { it.name }
}

internal fun TextToSpeech.applyVoice(profile: VoiceProfile, pitch: Float): Boolean {
    setPitch(pitch)
    val id = profile.voice.trim()
    val languageTag = profile.language.trim()
    return when {
        id.isNotEmpty() -> voices?.firstOrNull { it.name == id }?.let { setVoice(it) == TextToSpeech.SUCCESS } == true
        languageTag.isNotEmpty() -> setLanguage(Locale.forLanguageTag(languageTag)) >= TextToSpeech.LANG_AVAILABLE
        else -> defaultVoice?.let { setVoice(it) == TextToSpeech.SUCCESS } ?: true
    }
}

internal suspend fun testSpeech(
    context: Context, profiles: VoiceProfiles, profile: VoiceProfile, text: String, speed: Float, pitch: Float, chat: Boolean
) {
    if (profile.isNeuTts) {
        val homeDir = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
        NeuTtsEngine.ensureBuiltinVoices(context, homeDir)
        NeuTtsEngine.ensureDataAssets(context, homeDir)
        val bytes = NeuTtsEngine.synthesizeWav(homeDir, text, profile.voice, profile.language, context.cacheDir)
        playSpeechAudio(bytes, PlaybackControls(NeuTtsEngine.safeSpeed(speed)))
    } else if (profile.online) {
        val bytes = SpeechApi.synthesize(profiles, profile, text, if (chat) 1f else speed, pitch)
        playSpeechAudio(bytes, PlaybackControls(if (chat) speed else 1f))
    } else withDevice(context) { engine ->
        if (!engine.applyVoice(profile, pitch)) throw SpeechFailure(SpeechProblem.VOICE)
        engine.setSpeechRate(speed)
        val done = CompletableDeferred<Boolean>()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) { done.complete(true) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { done.complete(false) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { done.complete(false) }
        })
        if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "voice-test") != TextToSpeech.SUCCESS ||
            withTimeoutOrNull(60_000) { done.await() } != true) throw SpeechFailure(SpeechProblem.DEVICE)
    }
}
