package ai.antigem.data.voice

import java.io.File

/**
 * Pluggable external ONNX model slot (`~/.agents/models/`) for optional neural VAD
 * (`silero_vad.onnx`) and offline wake word (`wake_word.onnx`).
 *
 * Keeps the APK lean by not bundling 20–40 MB of binary weights; automatically falls back
 * to [FullDuplexBargeInMonitor]'s adaptive noise-floor + ZCR DSP detector when no external
 * model file is installed on the device.
 */
object OnnxVadAdapter {

    data class ModelStatus(
        val modelsDir: String,
        val sileroVadPresent: Boolean,
        val sileroVadBytes: Long,
        val wakeWordPresent: Boolean,
        val wakeWordBytes: Long
    ) {
        fun activeEngineLabel(): String = when {
            sileroVadPresent -> "Silero ONNX ready (${sileroVadBytes / 1024} KB)"
            else -> "DSP Fallback (Adaptive Floor + ZCR)"
        }
    }

    const val SILERO_FILENAME = "silero_vad.onnx"
    const val WAKE_WORD_FILENAME = "wake_word.onnx"

    fun inspect(homeDir: File): ModelStatus {
        val dir = File(homeDir, ".agents/models")
        val silero = File(dir, SILERO_FILENAME)
        val wake = File(dir, WAKE_WORD_FILENAME)
        return ModelStatus(
            modelsDir = dir.absolutePath,
            sileroVadPresent = silero.isFile && silero.length() > 1_024L,
            sileroVadBytes = if (silero.isFile) silero.length() else 0L,
            wakeWordPresent = wake.isFile && wake.length() > 1_024L,
            wakeWordBytes = if (wake.isFile) wake.length() else 0L
        )
    }

    fun ensureModelsDir(homeDir: File): File =
        File(homeDir, ".agents/models").apply { mkdirs() }
}
