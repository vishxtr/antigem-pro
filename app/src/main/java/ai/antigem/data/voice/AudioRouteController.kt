package ai.antigem.data.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build

/**
 * Shared audio routing controller for Jarvis / Live Call.
 * Fixes the Android 12+ earpiece bug on Moto G54 5G by enforcing
 * `MODE_IN_COMMUNICATION` + `setCommunicationDevice(speaker)` (with BT/wired priority)
 * and attaching hardware AEC/NS/AGC to the capture audio session.
 */
class AudioRouteController(context: Context) {

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var active: Boolean = false
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    /** Activates communication mode and routes audio to headset (if attached) or loudspeaker. */
    fun activate(preferSpeaker: Boolean = true): String {
        if (!active) {
            previousMode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            active = true
        }
        runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
            val headset = devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val target = when {
                headset != null -> headset
                preferSpeaker -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                else -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            val ok = target != null && runCatching { audioManager.setCommunicationDevice(target) }.getOrDefault(false)
            if (ok) {
                when (target.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
                    else -> "headset"
                }
            } else {
                "default"
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = preferSpeaker }
            if (preferSpeaker) "speaker" else "earpiece"
        }
    }

    /** Attaches hardware AcousticEchoCanceler, NoiseSuppressor, and AGC to [audioSessionId]. */
    fun attachEffects(audioSessionId: Int) {
        releaseEffects()
        if (audioSessionId <= 0) return
        val hw = ai.antigem.data.pro.HardwareControlStore.current()
        if (hw.aecEnabled && AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true } }.getOrNull()
        }
        if (hw.nsEnabled && NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(audioSessionId)?.apply { enabled = true } }.getOrNull()
        }
        if (hw.agcEnabled && AutomaticGainControl.isAvailable()) {
            agc = runCatching { AutomaticGainControl.create(audioSessionId)?.apply { enabled = true } }.getOrNull()
        }
    }

    fun releaseEffects() {
        runCatching { aec?.release() }; aec = null
        runCatching { ns?.release() }; ns = null
        runCatching { agc?.release() }; agc = null
    }

    /** Restores previous audio mode and clears communication device override. */
    fun release() {
        releaseEffects()
        if (!active) return
        active = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = false }
        }
        runCatching { audioManager.mode = previousMode }
    }

    companion object {
        /** Recommended playback attributes paired with `MODE_IN_COMMUNICATION`. */
        fun voicePlaybackAttributes(): AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
