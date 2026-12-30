package ai.antigem.data.pro

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Offline, zero-beep speech-to-text engine manager for Telegram TinyASR (`dkaraush/tinyasr`,
 * Apache-2.0, zero-dependency Rust INT4 Zipformer2).
 *
 * Model packs live outside the APK under `~/.agents/models/tinyasr/`:
 * - `en-es-it-pt.tzf` (~31 MB, English/Spanish/Italian/Portuguese)
 * - `hi-mr-ur.tzf` (~30 MB, Hindi/Marathi/Urdu — 10.4% WER vs Whisper Large v3's 27.5%)
 * - `tinylid.bin` (~4 MB, optional 78-language spoken language detector)
 *
 * Because TinyASR accuracy drops when auto-guessing mid-sentence Hinglish code-switching,
 * the user can explicitly pick [Mode.TINY_EN], [Mode.TINY_HI], [Mode.ANDROID] (best for
 * Hinglish / fallback), or [Mode.AUTO_FALLBACK].
 */
object TinyAsrEngine {

    private const val PREFS = "antipro_tinyasr"
    private const val KEY_MODE = "stt_mode"
    const val EN_PACK_FILE = "en-es-it-pt.tzf"
    const val HI_PACK_FILE = "hi-mr-ur.tzf"
    const val LID_FILE = "tinylid.bin"
    const val MIN_PACK_BYTES = 20_000_000L
    const val MIN_LID_BYTES = 2_000_000L
    const val SAMPLE_RATE_HZ = 16_000

    enum class Mode(val id: String, val label: String) {
        ANDROID("android", "Android STT (Hinglish)"),
        TINY_EN("tiny_en", "TinyASR EN (Offline)"),
        TINY_HI("tiny_hi", "TinyASR HI (Offline)"),
        AUTO_FALLBACK("auto", "Auto (TinyASR → Android)")
    }

    data class Status(
        val enReady: Boolean,
        val hiReady: Boolean,
        val lidReady: Boolean,
        val jniReady: Boolean,
        val mode: Mode,
        val recommendedThreads: Int
    ) {
        val anyPackReady: Boolean get() = enReady || hiReady
        val isEngineUsable: Boolean get() = jniReady && anyPackReady

        val summary: String
            get() {
                val packs = buildList {
                    if (enReady) add("EN")
                    if (hiReady) add("HI")
                    if (lidReady) add("LID")
                }
                val packStr = if (packs.isEmpty()) "no packs" else packs.joinToString("+")
                val rt = if (jniReady) "native OK" else "packs-only"
                return "TinyASR: $packStr · $rt · $recommendedThreads thr"
            }
    }

    private val _mode = MutableStateFlow(Mode.AUTO_FALLBACK)
    val mode: StateFlow<Mode> = _mode.asStateFlow()

    fun init(context: Context) {
        val raw = runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_MODE, Mode.AUTO_FALLBACK.id)
        }.getOrNull()
        _mode.value = Mode.entries.firstOrNull { it.id == raw } ?: Mode.AUTO_FALLBACK
    }

    fun setMode(context: Context, mode: Mode) {
        _mode.value = mode
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_MODE, mode.id).apply()
        }
    }

    fun setModeForTest(mode: Mode) {
        _mode.value = mode
    }

    fun modelsDir(homeDir: File): File = File(homeDir, ".agents/models/tinyasr")
    fun enPackFile(homeDir: File): File = File(modelsDir(homeDir), EN_PACK_FILE)
    fun hiPackFile(homeDir: File): File = File(modelsDir(homeDir), HI_PACK_FILE)
    fun lidFile(homeDir: File): File = File(modelsDir(homeDir), LID_FILE)

    /** Verifies [target] resolves strictly inside [parentDir] (blocks traversal/symlink escapes). */
    fun isPathInsideDir(target: File, parentDir: File): Boolean = runCatching {
        val parentPath = parentDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
        target.canonicalPath.startsWith(parentPath)
    }.getOrDefault(false)

    /** Sanitizes PCM float samples by replacing NaN/Infinity with 0 and clamping to [-1, 1]. */
    fun sanitizePcm(samples: FloatArray): FloatArray {
        val out = FloatArray(samples.size)
        for (i in samples.indices) {
            val v = samples[i]
            out[i] = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
        }
        return out
    }

    /** Zero-allocation in-place PCM sanitization for already-owned buffers. */
    fun sanitizePcmInPlace(samples: FloatArray): FloatArray {
        for (i in samples.indices) {
            val v = samples[i]
            if (!v.isFinite()) {
                samples[i] = 0f
            } else if (v < -1f) {
                samples[i] = -1f
            } else if (v > 1f) {
                samples[i] = 1f
            }
        }
        return samples
    }

    /** Computes which engine should handle STT given user mode, pack availability, and language hint. */
    fun resolveBackend(status: Status, languageHint: String = ""): Mode = when (status.mode) {
        Mode.ANDROID -> Mode.ANDROID
        Mode.TINY_EN -> if (status.jniReady && status.enReady) Mode.TINY_EN else Mode.ANDROID
        Mode.TINY_HI -> if (status.jniReady && status.hiReady) Mode.TINY_HI else Mode.ANDROID
        Mode.AUTO_FALLBACK -> {
            if (!status.jniReady) return Mode.ANDROID
            val lang = languageHint.trim().lowercase()
            val primary = lang.substringBefore('-').substringBefore('_')
            when {
                primary == "hi" && status.hiReady -> Mode.TINY_HI
                primary == "en" && status.enReady -> Mode.TINY_EN
                else -> Mode.ANDROID // Keep Android STT for ambiguous/Hinglish code-switching.
            }
        }
    }

    fun status(
        homeDir: File,
        cpuCores: Int = Runtime.getRuntime().availableProcessors(),
        thermalStatus: Int = ThermalGovernor.thermalStatus.value,
        jniAvailable: Boolean = TinyAsrJni.available
    ): Status {
        val en = enPackFile(homeDir)
        val hi = hiPackFile(homeDir)
        val lid = lidFile(homeDir)
        return Status(
            enReady = en.isFile && en.length() >= MIN_PACK_BYTES && isPathInsideDir(en, modelsDir(homeDir)),
            hiReady = hi.isFile && hi.length() >= MIN_PACK_BYTES && isPathInsideDir(hi, modelsDir(homeDir)),
            lidReady = lid.isFile && lid.length() >= MIN_LID_BYTES && isPathInsideDir(lid, modelsDir(homeDir)),
            jniReady = jniAvailable,
            mode = _mode.value,
            recommendedThreads = ThermalGovernor.recommendedThreads(cpuCores, thermalStatus)
        )
    }

    /** Returns the active `.tzf` model file for the chosen mode, or null if unavailable. */
    fun activePackFile(homeDir: File, resolvedMode: Mode): File? = when (resolvedMode) {
        Mode.TINY_EN -> enPackFile(homeDir).takeIf { it.isFile && it.length() >= MIN_PACK_BYTES }
        Mode.TINY_HI -> hiPackFile(homeDir).takeIf { it.isFile && it.length() >= MIN_PACK_BYTES }
        else -> null
    }
}
