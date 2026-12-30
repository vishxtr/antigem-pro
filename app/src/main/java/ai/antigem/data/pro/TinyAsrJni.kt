package ai.antigem.data.pro

import java.io.File

/**
 * Optional JNI bridge to `libtinyasr_jni.so` (Apache-2.0 `dkaraush/tinyasr`, 16 KB aligned, `arm64-v8a`).
 * Falls back cleanly to Android `SpeechRecognizer` whenever the native library is absent or fails to load.
 */
object TinyAsrJni {

    @Volatile private var loaded: Boolean? = null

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
     * Transcribes 16 kHz mono float PCM in [-1, 1] using the given `.tzf` model pack.
     * Returns null when JNI is unavailable, inputs are invalid, or decoding fails.
     */
    fun transcribePcm(modelFile: File, pcm16k: FloatArray, nThreads: Int): String? {
        if (!available || !modelFile.isFile || pcm16k.isEmpty()) return null
        val safePcm = TinyAsrEngine.sanitizePcm(pcm16k)
        val safeThreads = nThreads.coerceIn(1, 4)
        return runCatching {
            nativeTranscribe(modelFile.absolutePath, safePcm, safeThreads)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    @JvmStatic private external fun nativeVersion(): String
    @JvmStatic private external fun nativeTranscribe(modelPath: String, pcm16k: FloatArray, nThreads: Int): String?
}
