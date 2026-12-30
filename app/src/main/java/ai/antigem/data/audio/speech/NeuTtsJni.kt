package ai.antigem.data.audio.speech

import java.io.File

/**
 * Optional in-process JNI bridge to `libneutts.so` (16 KB aligned, `arm64-v8a`).
 * Keeps one persistent `neutts_model*` and cached `neutts_voice*` in native memory so
 * consecutive sentences avoid reloading the 76 MB GGUF weights.
 */
object NeuTtsJni {

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    private val lock = Any()
    private var modelHandle: Long = 0L
    private var loadedBackbone: String = ""
    private var loadedDecoder: String = ""
    private var loadedDataDir: String = ""
    private var loadedThreads: Int = 0

    val available: Boolean
        get() {
            if (!loadAttempted) {
                synchronized(lock) {
                    if (!loadAttempted) {
                        loadAttempted = true
                        loaded = runCatching {
                            System.loadLibrary("neutts")
                            System.loadLibrary("neutts_jni")
                            true
                        }.getOrDefault(false)
                    }
                }
            }
            return loaded
        }

    fun synthesizeWav(
        backbone: File,
        decoder: File,
        dataDir: File?,
        voiceFile: File,
        voiceText: String,
        voiceLang: String,
        text: String,
        lang: String,
        nThreads: Int,
        seed: Long = 0L
    ): ByteArray? {
        if (!available) return null
        val bbPath = backbone.absolutePath
        val decPath = decoder.absolutePath
        val dataPath = dataDir?.takeIf { it.isDirectory }?.absolutePath.orEmpty()
        synchronized(lock) {
            val needsReopen = modelHandle == 0L ||
                loadedBackbone != bbPath ||
                loadedDecoder != decPath ||
                loadedDataDir != dataPath ||
                loadedThreads != nThreads
            if (needsReopen) {
                if (modelHandle != 0L) {
                    runCatching { nativeClose(modelHandle) }
                    modelHandle = 0L
                }
                val h = runCatching { nativeOpen(bbPath, decPath, dataPath, nThreads) }.getOrDefault(0L)
                if (h == 0L) return null
                modelHandle = h
                loadedBackbone = bbPath
                loadedDecoder = decPath
                loadedDataDir = dataPath
                loadedThreads = nThreads
            }
            return runCatching {
                nativeSynthesizeWav(
                    modelHandle,
                    voiceFile.absolutePath,
                    voiceText,
                    voiceLang,
                    text,
                    lang,
                    seed
                )
            }.getOrNull()
        }
    }

    fun release() {
        synchronized(lock) {
            if (modelHandle != 0L && loaded) {
                runCatching { nativeClose(modelHandle) }
            }
            modelHandle = 0L
            loadedBackbone = ""
            loadedDecoder = ""
            loadedDataDir = ""
            loadedThreads = 0
        }
    }

    fun version(): String? = if (!available) null else runCatching { nativeVersion() }.getOrNull()
    fun lastError(): String? = if (!available) null else runCatching { nativeLastError() }.getOrNull()

    private external fun nativeOpen(backbonePath: String, decoderPath: String, dataDir: String, nThreads: Int): Long
    private external fun nativeClose(handle: Long)
    private external fun nativeSynthesizeWav(
        handle: Long,
        voicePath: String,
        voiceText: String,
        voiceLang: String,
        text: String,
        lang: String,
        seed: Long
    ): ByteArray?
    private external fun nativeVersion(): String
    private external fun nativeLastError(): String
}
