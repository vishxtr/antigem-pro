package ai.antigem.data.jarvis

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import ai.antigem.data.audio.SpeechTranscriber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Continuous dictation using the device's own speech recognizer, tuned to behave like Gemini Live:
 * - Extended silence windows keep the mic open longer instead of cutting off between breaths.
 * - Generation-guarded scheduling cancels all stale restart runnables on pause/stop/cancel.
 * - Exponential backoff + retry cap prevents rapid chime-spam loops when the recognizer is busy.
 * - Optional brief beep suppression on silent internal restarts (always safely restored).
 */
class AndroidSpeechTranscriber(
    context: Context,
    private val language: () -> String
) : SpeechTranscriber {

    companion object {
        private const val COMPLETE_SILENCE_MS = 60_000L
        private const val POSSIBLE_SILENCE_MS = 8_000L
        private const val MINIMUM_LISTEN_MS = 15_000L
        private const val MAX_CONSECUTIVE_ERRORS = 5
        private const val MUTE_RESTORE_MS = 450L

        /**
         * On Android 15 (e.g., Moto G54 5G), Google's SpeechRecognizer plays its mic-open/close
         * earcon chime on STREAM_MUSIC. Mute STREAM_MUSIC briefly ONLY when full-duplex is enabled
         * and no media/music is actively playing so we never cut off Spotify/YouTube/TTS.
         */
        fun shouldMuteMusicForEarcon(fullDuplexEnabled: Boolean, isMusicActive: Boolean): Boolean =
            fullDuplexEnabled && !isMusicActive
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _amp = MutableStateFlow(0.08f)
    override val latestAmplitude: StateFlow<Float> = _amp.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    @Volatile private var active = false
    @Volatile private var paused = false
    @Volatile private var lastPartial = ""
    @Volatile private var sessionGen = 0
    @Volatile private var errorStreak = 0
    @Volatile private var beepMuted = false
    @Volatile private var musicMuted = false
    private var unmuteRunnable: Runnable? = null

    private var onPartial: (String) -> Unit = {}
    private var onFinal: (String) -> Unit = {}
    private var onError: (String) -> Unit = {}

    override fun startTranscriptionSession(
        scope: CoroutineScope,
        cascadeId: String,
        preCursorText: String,
        postCursorText: String,
        onPartialText: (String) -> Unit,
        onFinalText: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        this.onPartial = onPartialText
        this.onFinal = onFinalText
        this.onError = onError
        active = true
        paused = false
        lastPartial = ""
        errorStreak = 0
        val gen = ++sessionGen
        main.removeCallbacksAndMessages(null)
        val suppressInitial = ai.antigem.data.voice.FullDuplexBargeInMonitor.enabled
        main.post { if (gen == sessionGen) begin(gen, silentRestart = suppressInitial) }
    }

    private fun schedule(gen: Int, delayMs: Long, action: () -> Unit) {
        if (!active || paused || gen != sessionGen) return
        main.postDelayed({
            if (active && !paused && gen == sessionGen) action()
        }, delayMs)
    }

    private fun begin(gen: Int, silentRestart: Boolean) {
        if (!active || paused || gen != sessionGen) return
        if (!SpeechRecognizer.isRecognitionAvailable(app)) {
            active = false
            onError("This device has no speech recognizer. Install or enable Google speech services.")
            return
        }
        destroyRecognizer()
        recognizer = SpeechRecognizer.createSpeechRecognizer(app).also { it.setRecognitionListener(listener) }
        listen(gen, silentRestart)
    }

    private fun listen(gen: Int, silentRestart: Boolean) {
        if (!active || paused || gen != sessionGen) return
        if (silentRestart || ai.antigem.data.voice.FullDuplexBargeInMonitor.enabled) suppressBeepBriefly()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language().ifBlank { "en" })
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Keep the recognizer continuously open instead of cutting off and restarting on every short pause.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, COMPLETE_SILENCE_MS)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, POSSIBLE_SILENCE_MS)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, MINIMUM_LISTEN_MS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_BIASING_DEVICE_CONTEXT, true)
            }
        }
        runCatching { recognizer?.startListening(intent) }
            .onFailure {
                restoreBeep()
                schedule(gen, 800L) { begin(gen, silentRestart = true) }
            }
    }

    private fun suppressBeepBriefly() {
        val am = audioManager ?: return
        if (beepMuted) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
                val muteMusic = shouldMuteMusicForEarcon(
                    ai.antigem.data.voice.FullDuplexBargeInMonitor.enabled,
                    am.isMusicActive
                )
                if (muteMusic) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                    musicMuted = true
                }
                beepMuted = true
                val r = Runnable { restoreBeep() }
                unmuteRunnable = r
                main.postDelayed(r, MUTE_RESTORE_MS)
            }
        }
    }

    private fun restoreBeep() {
        unmuteRunnable?.let { main.removeCallbacks(it) }
        unmuteRunnable = null
        if (!beepMuted && !musicMuted) return
        val am = audioManager ?: return
        val wasMusicMuted = musicMuted
        val wasBeepMuted = beepMuted
        beepMuted = false
        musicMuted = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (wasBeepMuted) {
                    am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                    am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
                }
                if (wasMusicMuted) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                }
            }
        }
    }

    private fun destroyRecognizer() {
        val hadRec = recognizer != null
        if (hadRec && ai.antigem.data.voice.FullDuplexBargeInMonitor.enabled) {
            suppressBeepBriefly()
        }
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        if (!hadRec) restoreBeep()
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            errorStreak = 0
            restoreBeep()
        }

        override fun onBeginningOfSpeech() {
            errorStreak = 0
        }

        override fun onRmsChanged(rmsdB: Float) {
            _amp.value = ((rmsdB + 2f) / 12f).coerceIn(0.08f, 1f)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (t.isNotBlank()) {
                errorStreak = 0
                lastPartial = t
                onPartial(t)
            }
        }

        override fun onResults(results: Bundle?) {
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().ifBlank { lastPartial }
            lastPartial = ""
            errorStreak = 0
            if (t.isNotBlank()) onFinal(VoiceLexiconFixer.fix(t))
            val gen = sessionGen
            schedule(gen, 220L) { listen(gen, silentRestart = true) }
        }

        override fun onError(error: Int) {
            restoreBeep()
            if (!active || paused) return
            val gen = sessionGen
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    val t = lastPartial
                    lastPartial = ""
                    if (t.isNotBlank()) onFinal(VoiceLexiconFixer.fix(t))
                    // Gentle, quiet re-arm without rapid beep spam.
                    schedule(gen, 450L) { listen(gen, silentRestart = true) }
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    errorStreak++
                    if (errorStreak > MAX_CONSECUTIVE_ERRORS) {
                        active = false
                        this@AndroidSpeechTranscriber.onError("Speech recognizer stayed busy. Tap mic to retry.")
                        return
                    }
                    val backoff = (400L * (1L shl (errorStreak - 1))).coerceAtMost(3_200L)
                    schedule(gen, backoff) { begin(gen, silentRestart = true) }
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    active = false
                    this@AndroidSpeechTranscriber.onError("Microphone permission is missing.")
                }
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                    errorStreak++
                    if (errorStreak == 1) {
                        this@AndroidSpeechTranscriber.onError("Speech recognition needs a connection right now.")
                    }
                    if (errorStreak <= MAX_CONSECUTIVE_ERRORS) {
                        val backoff = (1_500L * errorStreak).coerceAtMost(6_000L)
                        schedule(gen, backoff) { begin(gen, silentRestart = true) }
                    } else {
                        active = false
                        this@AndroidSpeechTranscriber.onError("Speech recognition offline after retries. Tap mic to retry.")
                    }
                }
                else -> {
                    errorStreak++
                    if (errorStreak <= MAX_CONSECUTIVE_ERRORS) {
                        val backoff = (450L * errorStreak).coerceAtMost(3_000L)
                        schedule(gen, backoff) { begin(gen, silentRestart = true) }
                    } else {
                        active = false
                        this@AndroidSpeechTranscriber.onError("Speech recognizer stopped after errors. Tap mic to retry.")
                    }
                }
            }
        }
    }

    override fun stopTranscriptionSession(onDone: ((String) -> Unit)?) {
        val rest = lastPartial
        lastPartial = ""
        active = false
        paused = false
        ++sessionGen
        main.removeCallbacksAndMessages(null)
        main.post {
            destroyRecognizer()
            restoreBeep()
        }
        onDone?.invoke(rest)
    }

    override fun cancelTranscriptionSession() {
        active = false
        paused = false
        lastPartial = ""
        ++sessionGen
        main.removeCallbacksAndMessages(null)
        main.post {
            destroyRecognizer()
            restoreBeep()
        }
    }

    override fun pauseTranscriptionSession() {
        paused = true
        ++sessionGen
        main.removeCallbacksAndMessages(null)
        main.post {
            restoreBeep()
            runCatching { recognizer?.cancel() }
        }
    }

    override fun resumeTranscriptionSession() {
        if (!active) return
        paused = false
        val gen = ++sessionGen
        main.removeCallbacksAndMessages(null)
        main.post { listen(gen, silentRestart = true) }
    }
}
