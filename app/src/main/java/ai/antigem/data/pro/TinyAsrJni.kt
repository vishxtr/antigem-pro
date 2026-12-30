package ai.antigem.data.pro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Optional JNI bridge to `libtinyasr_jni.so` (Apache-2.0 `dkaraush/tinyasr`, 16 KB aligned, `arm64-v8a`).
 * Falls back cleanly to Android `SpeechRecognizer` whenever the native library is absent or fails to load.
 */
object TinyAsrJni {

    @Volatile private var loaded: Boolean? = null
    private val _lastDecodeMs = MutableStateFlow(0L)
    val lastDecodeMs: StateFlow<Long> = _lastDecodeMs.asStateFlow()

    val available: Boolean
        get() {
            loaded?.let { return it }
            synchronized(this) {
                loaded?.let { return it }
                val ok = runCatching {
                    System.loadLibrary("tinyasr_jni")
                    nativeVersion().isNotBlank()
                }.getOrDefault(false)
                loaded = ok
                return ok
            }
        }

    fun version(): String = if (available) runCatching { nativeVersion() }.getOrDefault("unavailable") else "unavailable"

    /**
     * Pre-loads [modelFile] into the native persistent cache using a tiny 100 ms silent frame
     * so the user's first voice turn avoids disk/model initialization lag.
     */
    fun warmUp(modelFile: File, nThreads: Int): Boolean {
        if (!available || !modelFile.isFile) return false
        val startNs = System.nanoTime()
        val ok = runCatching {
            nativeTranscribe(modelFile.absolutePath, FloatArray(1_600), nThreads.coerceIn(1, 4))
            true
        }.getOrDefault(false)
        if (ok) {
            _lastDecodeMs.value = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        }
        return ok
    }

    /**
     * Transcribes 16 kHz mono float PCM in [-1, 1] using the given `.tzf` model pack.
     * Returns null when JNI is unavailable, inputs are invalid, or decoding fails.
     */
    fun transcribePcm(modelFile: File, pcm16k: FloatArray, nThreads: Int): String? {
        if (!available || !modelFile.isFile || pcm16k.isEmpty()) return null
        var needsSanitize = false
        for (i in pcm16k.indices) {
            val v = pcm16k[i]
            if (!v.isFinite() || v < -1f || v > 1f) {
                needsSanitize = true
                break
            }
        }
        val safePcm = if (needsSanitize) TinyAsrEngine.sanitizePcm(pcm16k) else pcm16k
        val safeThreads = nThreads.coerceIn(1, 4)
        val startNs = System.nanoTime()
        val result = runCatching {
            nativeTranscribe(modelFile.absolutePath, safePcm, safeThreads)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
        _lastDecodeMs.value = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        return result
    }

    @JvmStatic private external fun nativeVersion(): String
    @JvmStatic private external fun nativeTranscribe(modelPath: String, pcm16k: FloatArray, nThreads: Int): String?
}
