package ai.antigem.data.pro

import java.io.File
import kotlin.math.sqrt

/**
 * Lightweight, zero-allocation dual-stage VAD (RMS energy + zero-crossing rate) and
 * on-demand `ten-vad` / `sherpa-onnx` wake-word model manager under `~/.agents/models/vad/`.
 *
 * No heavy ONNX runtime or model weights are bundled inside the APK by default; when
 * optional models are placed in `vadDir(homeDir)`, [status] reports them ready.
 */
object WakeWordVadEngine {

    data class Status(
        val tenVadInstalled: Boolean,
        val kwsModelInstalled: Boolean,
        val vadDirPath: String
    )

    fun vadDir(homeDir: File): File = File(homeDir, ".agents/models/vad")

    fun status(homeDir: File): Status {
        val dir = vadDir(homeDir)
        val hasTenVad = File(dir, "ten-vad.onnx").let { it.isFile && it.length() > 1024L }
        val hasKws = dir.isDirectory && dir.listFiles()?.any {
            it.isFile && (it.name.endsWith(".onnx") && it.name != "ten-vad.onnx")
        } == true
        return Status(hasTenVad, hasKws, dir.absolutePath)
    }

    /** Fast dual-stage speech frame gate rejecting low-frequency hum and high-frequency hiss. */
    fun isLikelySpeechFrame(samples: FloatArray, count: Int = samples.size, rmsThreshold: Float = 0.015f): Boolean {
        val n = count.coerceIn(0, samples.size)
        if (n < 16) return false
        var sumSq = 0.0
        var crossings = 0
        var prev = samples[0]
        for (i in 0 until n) {
            val v = samples[i]
            if (v.isFinite()) {
                sumSq += v * v
                if ((v >= 0f && prev < 0f) || (v < 0f && prev >= 0f)) crossings++
                prev = v
            }
        }
        val rms = sqrt(sumSq / n).toFloat()
        if (rms < rmsThreshold) return false
        val zcr = crossings.toFloat() / n.toFloat()
        // Typical voiced speech @ 16 kHz falls between 0.02 and 0.35 zero-crossings per sample
        return zcr in 0.01f..0.42f
    }
}
