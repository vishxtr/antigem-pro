package ai.antigem.data.pro

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for manual AND Jarvis-self-adjustable hardware, audio DSP,
 * mic sensitivity, VAD timing, and app-wide performance profile controls.
 *
 * All writes are strictly clamped to safe bounds and optionally gated by [selfTuneAllowed]
 * when invoked autonomously by Jarvis.
 */
object HardwareControlStore {

    enum class AudioSourceMode(val label: String, val androidSource: Int) {
        COMM("Comm", MediaRecorder.AudioSource.VOICE_COMMUNICATION),
        RECOG("Recog", MediaRecorder.AudioSource.VOICE_RECOGNITION),
        MIC("Raw", MediaRecorder.AudioSource.MIC);

        companion object {
            fun fromName(name: String?): AudioSourceMode = when (name?.trim()?.uppercase()) {
                "RECOG", "VOICE_RECOGNITION" -> RECOG
                "MIC", "RAW" -> MIC
                else -> COMM
            }
        }
    }

    enum class PerfProfile(val label: String) {
        TURBO("TURBO"),
        BALANCED("BALANCED"),
        BATTERY_THERMAL("BATTERY");

        companion object {
            fun fromName(name: String?): PerfProfile = when (name?.trim()?.uppercase()) {
                "TURBO", "FAST" -> TURBO
                "BATTERY", "BATTERY_THERMAL", "ECO", "THERMAL" -> BATTERY_THERMAL
                else -> BALANCED
            }
        }
    }

    enum class VoicePipelinePreset(val label: String) {
        LIVE_DUPLEX("Live Duplex"),
        QUIET_ROOM("Quiet Room"),
        NOISY_STREET("Noisy Street"),
        STUDIO_ACCURACY("Studio");

        companion object {
            fun fromName(name: String?): VoicePipelinePreset = when (name?.trim()?.uppercase()?.replace(' ', '_')) {
                "QUIET_ROOM", "QUIET", "WHISPER" -> QUIET_ROOM
                "NOISY_STREET", "NOISY", "OUTDOOR", "TRAFFIC" -> NOISY_STREET
                "STUDIO_ACCURACY", "STUDIO", "DICTATION", "ACCURATE" -> STUDIO_ACCURACY
                else -> LIVE_DUPLEX
            }
        }
    }

    data class Config(
        val micGain: Float = 1.0f,
        val autoGainAdaptive: Boolean = true,
        val audioSource: AudioSourceMode = AudioSourceMode.COMM,
        val aecEnabled: Boolean = true,
        val nsEnabled: Boolean = true,
        val agcEnabled: Boolean = true,
        val vadThreshold: Float = 0.012f,
        val bargeInThresholdRms: Double = 1150.0,
        val echoBoostMultiplier: Double = 1.30,
        val shortTurnSilenceMs: Long = 420L,
        val longTurnSilenceMs: Long = 620L,
        val selfTuneAllowed: Boolean = true,
        val perfProfile: PerfProfile = PerfProfile.BALANCED,
        val voicePreset: VoicePipelinePreset = VoicePipelinePreset.LIVE_DUPLEX
    )

    private const val PREFS = "antipro_hardware_controls"
    private val _config = MutableStateFlow(Config())
    val config: StateFlow<Config> = _config.asStateFlow()

    @Volatile private var prefsRef: android.content.SharedPreferences? = null
    @Volatile private var lastAmbientNoiseFloor: Float = 0.006f

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefsRef = prefs
        _config.value = Config(
            micGain = prefs.getFloat("mic_gain", 1.0f).coerceIn(0.5f, 4.0f),
            autoGainAdaptive = prefs.getBoolean("auto_gain_adaptive", true),
            audioSource = AudioSourceMode.fromName(prefs.getString("audio_source", "COMM")),
            aecEnabled = prefs.getBoolean("aec_enabled", true),
            nsEnabled = prefs.getBoolean("ns_enabled", true),
            agcEnabled = prefs.getBoolean("agc_enabled", true),
            vadThreshold = prefs.getFloat("vad_threshold", 0.012f).coerceIn(0.005f, 0.06f),
            bargeInThresholdRms = prefs.getFloat("barge_in_rms", 1150f).toDouble().coerceIn(500.0, 3500.0),
            echoBoostMultiplier = prefs.getFloat("echo_boost", 1.30f).toDouble().coerceIn(1.0, 2.2),
            shortTurnSilenceMs = prefs.getLong("short_turn_ms", 420L).coerceIn(240L, 1200L),
            longTurnSilenceMs = prefs.getLong("long_turn_ms", 620L).coerceIn(360L, 2000L),
            selfTuneAllowed = prefs.getBoolean("self_tune_allowed", true),
            perfProfile = PerfProfile.fromName(prefs.getString("perf_profile", "BALANCED")),
            voicePreset = VoicePipelinePreset.fromName(prefs.getString("voice_preset", "LIVE_DUPLEX"))
        )
    }

    fun current(): Config = _config.value

    fun reportAmbientNoiseFloor(floor: Float) {
        if (floor.isFinite() && floor >= 0f) lastAmbientNoiseFloor = floor.coerceIn(0.001f, 0.1f)
    }

    fun ambientNoiseFloor(): Float = lastAmbientNoiseFloor

    private fun commit(next: Config) {
        val clamped = next.copy(
            micGain = if (next.micGain.isFinite()) next.micGain.coerceIn(0.5f, 4.0f) else 1.0f,
            vadThreshold = if (next.vadThreshold.isFinite()) next.vadThreshold.coerceIn(0.005f, 0.06f) else 0.012f,
            bargeInThresholdRms = if (next.bargeInThresholdRms.isFinite()) next.bargeInThresholdRms.coerceIn(500.0, 3500.0) else 1150.0,
            echoBoostMultiplier = if (next.echoBoostMultiplier.isFinite()) next.echoBoostMultiplier.coerceIn(1.0, 2.2) else 1.30,
            shortTurnSilenceMs = next.shortTurnSilenceMs.coerceIn(240L, 1200L),
            longTurnSilenceMs = next.longTurnSilenceMs.coerceIn(360L, 2000L)
        )
        _config.value = clamped
        prefsRef?.edit()
            ?.putFloat("mic_gain", clamped.micGain)
            ?.putBoolean("auto_gain_adaptive", clamped.autoGainAdaptive)
            ?.putString("audio_source", clamped.audioSource.name)
            ?.putBoolean("aec_enabled", clamped.aecEnabled)
            ?.putBoolean("ns_enabled", clamped.nsEnabled)
            ?.putBoolean("agc_enabled", clamped.agcEnabled)
            ?.putFloat("vad_threshold", clamped.vadThreshold)
            ?.putFloat("barge_in_rms", clamped.bargeInThresholdRms.toFloat())
            ?.putFloat("echo_boost", clamped.echoBoostMultiplier.toFloat())
            ?.putLong("short_turn_ms", clamped.shortTurnSilenceMs)
            ?.putLong("long_turn_ms", clamped.longTurnSilenceMs)
            ?.putBoolean("self_tune_allowed", clamped.selfTuneAllowed)
            ?.putString("perf_profile", clamped.perfProfile.name)
            ?.putString("voice_preset", clamped.voicePreset.name)
            ?.apply()
    }

    /** Updates one control. When [fromAgent] is true, enforces [Config.selfTuneAllowed]. */
    fun setKey(key: String, value: String, fromAgent: Boolean = false): Result<String> {
        val c = _config.value
        val k = key.trim().lowercase()
        if (fromAgent && !c.selfTuneAllowed && k != "self_tune_allowed") {
            return Result.failure(SecurityException("Jarvis self-tuning is locked by the user."))
        }
        val updated = when (k) {
            "mic_gain" -> {
                val v = value.toFloatOrNull() ?: return Result.failure(IllegalArgumentException("Expected float for mic_gain"))
                c.copy(micGain = v)
            }
            "auto_gain_adaptive" -> c.copy(autoGainAdaptive = parseBool(value))
            "audio_source" -> c.copy(audioSource = AudioSourceMode.fromName(value))
            "aec_enabled", "aec" -> c.copy(aecEnabled = parseBool(value))
            "ns_enabled", "ns" -> c.copy(nsEnabled = parseBool(value))
            "agc_enabled", "agc" -> c.copy(agcEnabled = parseBool(value))
            "vad_threshold" -> {
                val v = value.toFloatOrNull() ?: return Result.failure(IllegalArgumentException("Expected float for vad_threshold"))
                c.copy(vadThreshold = v)
            }
            "barge_in_threshold_rms", "barge_in_rms" -> {
                val v = value.toDoubleOrNull() ?: return Result.failure(IllegalArgumentException("Expected number for barge_in_threshold_rms"))
                c.copy(bargeInThresholdRms = v)
            }
            "echo_boost_multiplier", "echo_boost" -> {
                val v = value.toDoubleOrNull() ?: return Result.failure(IllegalArgumentException("Expected number for echo_boost_multiplier"))
                c.copy(echoBoostMultiplier = v)
            }
            "short_turn_silence_ms" -> {
                val v = value.toLongOrNull() ?: return Result.failure(IllegalArgumentException("Expected integer for short_turn_silence_ms"))
                c.copy(shortTurnSilenceMs = v)
            }
            "long_turn_silence_ms" -> {
                val v = value.toLongOrNull() ?: return Result.failure(IllegalArgumentException("Expected integer for long_turn_silence_ms"))
                c.copy(longTurnSilenceMs = v)
            }
            "self_tune_allowed" -> {
                if (fromAgent) return Result.failure(SecurityException("Only the user can change self_tune_allowed."))
                c.copy(selfTuneAllowed = parseBool(value))
            }
            "perf_profile", "profile" -> return applyProfile(PerfProfile.fromName(value), fromAgent)
            "voice_preset", "preset" -> return applyVoicePreset(VoicePipelinePreset.fromName(value), fromAgent)
            else -> return Result.failure(IllegalArgumentException("Unknown hardware control '$key'."))
        }
        commit(updated)
        return Result.success("Set $k = $value")
    }

    /** Applies a best-in-class tuned voice pipeline preset (source, gain, DSP FX, VAD, turn timing, barge-in). */
    fun applyVoicePreset(preset: VoicePipelinePreset, fromAgent: Boolean = false): Result<String> {
        val c = _config.value
        if (fromAgent && !c.selfTuneAllowed) {
            return Result.failure(SecurityException("Jarvis self-tuning is locked by the user."))
        }
        val next = when (preset) {
            VoicePipelinePreset.LIVE_DUPLEX -> c.copy(
                voicePreset = preset,
                audioSource = AudioSourceMode.RECOG,
                micGain = 1.35f,
                aecEnabled = true,
                nsEnabled = true,
                agcEnabled = true,
                vadThreshold = 0.012f,
                bargeInThresholdRms = 1050.0,
                echoBoostMultiplier = 1.35,
                shortTurnSilenceMs = 340L,
                longTurnSilenceMs = 520L
            )
            VoicePipelinePreset.QUIET_ROOM -> c.copy(
                voicePreset = preset,
                audioSource = AudioSourceMode.RECOG,
                micGain = 2.10f,
                aecEnabled = true,
                nsEnabled = true,
                agcEnabled = true,
                vadThreshold = 0.009f,
                bargeInThresholdRms = 900.0,
                echoBoostMultiplier = 1.25,
                shortTurnSilenceMs = 380L,
                longTurnSilenceMs = 580L
            )
            VoicePipelinePreset.NOISY_STREET -> c.copy(
                voicePreset = preset,
                audioSource = AudioSourceMode.COMM,
                micGain = 0.90f,
                aecEnabled = true,
                nsEnabled = true,
                agcEnabled = true,
                vadThreshold = 0.024f,
                bargeInThresholdRms = 1550.0,
                echoBoostMultiplier = 1.50,
                shortTurnSilenceMs = 460L,
                longTurnSilenceMs = 680L
            )
            VoicePipelinePreset.STUDIO_ACCURACY -> c.copy(
                voicePreset = preset,
                audioSource = AudioSourceMode.RECOG,
                micGain = 1.20f,
                aecEnabled = true,
                nsEnabled = true,
                agcEnabled = false,
                vadThreshold = 0.012f,
                bargeInThresholdRms = 1350.0,
                echoBoostMultiplier = 1.35,
                shortTurnSilenceMs = 560L,
                longTurnSilenceMs = 900L
            )
        }
        commit(next)
        return Result.success("Voice preset set to ${preset.label}.")
    }

    /** Applies an app-wide performance profile tuned for Dimensity 7020 / Moto G54 5G. */
    fun applyProfile(profile: PerfProfile, fromAgent: Boolean = false): Result<String> {
        val c = _config.value
        if (fromAgent && !c.selfTuneAllowed) {
            return Result.failure(SecurityException("Jarvis self-tuning is locked by the user."))
        }
        val next = when (profile) {
            PerfProfile.TURBO -> c.copy(
                perfProfile = profile,
                shortTurnSilenceMs = 340L,
                longTurnSilenceMs = 520L,
                bargeInThresholdRms = 1050.0,
                echoBoostMultiplier = 1.25
            )
            PerfProfile.BALANCED -> c.copy(
                perfProfile = profile,
                shortTurnSilenceMs = 420L,
                longTurnSilenceMs = 620L,
                bargeInThresholdRms = 1150.0,
                echoBoostMultiplier = 1.30
            )
            PerfProfile.BATTERY_THERMAL -> c.copy(
                perfProfile = profile,
                shortTurnSilenceMs = 560L,
                longTurnSilenceMs = 820L,
                bargeInThresholdRms = 1350.0,
                echoBoostMultiplier = 1.45
            )
        }
        commit(next)
        return Result.success("Applied profile ${profile.label}.")
    }

    /** Computes ideal mic gain & VAD threshold from measured ambient room noise floor. */
    fun autoCalibrate(measuredNoiseFloor: Float = lastAmbientNoiseFloor, fromAgent: Boolean = false): Result<String> {
        val c = _config.value
        if (fromAgent && !c.selfTuneAllowed) {
            return Result.failure(SecurityException("Jarvis self-tuning is locked by the user."))
        }
        val floor = if (measuredNoiseFloor.isFinite()) measuredNoiseFloor.coerceIn(0.002f, 0.06f) else 0.006f
        val (gain, vad) = when {
            floor < 0.007f -> 1.8f to 0.011f // Quiet room: boost mic gently, responsive VAD
            floor < 0.016f -> 1.2f to 0.016f // Normal room
            else -> 0.85f to (floor * 2.4f).coerceIn(0.022f, 0.05f) // Noisy room: lower gain, stricter VAD
        }
        commit(c.copy(micGain = gain, vadThreshold = vad, agcEnabled = true, nsEnabled = true))
        return Result.success("Calibrated: floor=${"%.4f".format(floor)} -> gain=${"%.2f".format(gain)}x, vad=${"%.3f".format(vad)}")
    }

    fun resetDefaults() {
        commit(Config())
    }

    fun canWriteSystemSettings(context: Context): Boolean = runCatching {
        Settings.System.canWrite(context)
    }.getOrDefault(false)

    fun openWriteSettingsScreen(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun setScreenBrightness(context: Context, level0to255: Int): Result<String> = runCatching {
        if (!canWriteSystemSettings(context)) {
            throw SecurityException("Grant 'Modify system settings' (WRITE_SETTINGS) first.")
        }
        val clamped = level0to255.coerceIn(10, 255)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, clamped)
        "Screen brightness set to $clamped/255."
    }

    fun recommendedComputeThreads(cpuCores: Int = Runtime.getRuntime().availableProcessors(), thermalStatus: Int = 0): Int {
        if (thermalStatus >= 2 || _config.value.perfProfile == PerfProfile.BATTERY_THERMAL) return 1
        return LocalModelRegistry.recommendedMobileThreads(cpuCores)
    }

    private fun parseBool(raw: String): Boolean = when (raw.trim().lowercase()) {
        "1", "true", "on", "yes" -> true
        else -> false
    }

    fun clearForTests() {
        prefsRef = null
        lastAmbientNoiseFloor = 0.006f
        _config.value = Config()
    }
}
