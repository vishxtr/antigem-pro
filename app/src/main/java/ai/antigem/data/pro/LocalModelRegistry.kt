package ai.antigem.data.pro

import java.io.File

/**
 * Hardware-aware registry for optional external offline models & lightweight arm64 tools
 * stored under `~/.agents/models/` (never bloating the base APK).
 *
 * Tuned for mid-range ARM64 phones such as Moto G54 5G (Dimensity 7020, 12 GB RAM,
 * Armv8.2-A, no desktop GPU): caps background inference to 2 CPU threads so the 120 Hz UI
 * stays responsive and thermals/battery stay cool.
 */
object LocalModelRegistry {

    enum class Status { READY, MISSING, LOW_STORAGE }

    data class ModelSpec(
        val id: String,
        val label: String,
        val relativePath: String,
        val approxSizeMb: Int,
        val minBytes: Long,
        val recommendedThreads: Int,
        val note: String,
        val downloadUrl: String? = null,
        val isGzip: Boolean = false,
        val isGated: Boolean = false,
        val executable: Boolean = false
    )

    data class ModelState(
        val spec: ModelSpec,
        val status: Status,
        val actualBytes: Long
    )

    val SPECS = listOf(
        ModelSpec(
            id = "silero_vad",
            label = "Silero VAD (ONNX)",
            relativePath = "silero_vad.onnx",
            approxSizeMb = 2,
            minBytes = 1_000_000L,
            recommendedThreads = 1,
            note = "Neural speech barge-in (fallback: Adaptive Floor + ZCR DSP)",
            downloadUrl = "https://github.com/snakers4/silero-vad/raw/master/src/silero_vad/data/silero_vad.onnx"
        ),
        ModelSpec(
            id = "wake_word",
            label = "Wake Word (ONNX)",
            relativePath = "wake_word.onnx",
            approxSizeMb = 4,
            minBytes = 1_024L,
            recommendedThreads = 1,
            note = "Offline keyword spotting (bring your custom ONNX model)"
        ),
        ModelSpec(
            id = "neutts_mini_1",
            label = "NeuTTS Mini 1 Backbone (Q8_0)",
            relativePath = "neutts/neutts-backbone-q8_0.gguf",
            approxSizeMb = 52,
            minBytes = 10_000_000L,
            recommendedThreads = 2,
            note = "Offline CPU TTS backbone (9 langs, ~48ms first word; gated HF token required)",
            downloadUrl = "https://huggingface.co/neuphonic/neutts-mini-1/resolve/main/neutts-backbone-q8_0.gguf",
            isGated = true
        ),
        ModelSpec(
            id = "neutts_decoder_q8",
            label = "NeuTTS Mini 1 Decoder (Q8_0)",
            relativePath = "neutts/neutts-decoder-q8_0.gguf",
            approxSizeMb = 24,
            minBytes = 5_000_000L,
            recommendedThreads = 2,
            note = "Required companion audio decoder for NeuTTS Mini 1 (gated HF token required)",
            downloadUrl = "https://huggingface.co/neuphonic/neutts-mini-1/resolve/main/neutts-decoder-q8_0.gguf",
            isGated = true
        ),
        ModelSpec(
            id = "ocria_nano_15",
            label = "OCRia Nano 1.5",
            relativePath = "ocria/model.onnx",
            approxSizeMb = 55,
            minBytes = 5_000_000L,
            recommendedThreads = 2,
            note = "Offline CPU PDF/document OCR for Property CRM & bills (manual install)"
        ),
        ModelSpec(
            id = "blood_browser",
            label = "Blood Browser (arm64)",
            relativePath = "bin/blood-browser",
            approxSizeMb = 13,
            minBytes = 5_000_000L,
            recommendedThreads = 2,
            note = "Read-only public web Markdown MCP v0.1.11 (no logins/banking; Linux arm64)",
            downloadUrl = "https://github.com/context-dot-dev/blood-browser/releases/download/v0.1.11/blood-browser-linux-arm64.gz",
            isGzip = true,
            executable = true
        ),
        ModelSpec(
            id = "tinyasr_en",
            label = "TinyASR English Pack",
            relativePath = "tinyasr/en-es-it-pt.tzf",
            approxSizeMb = 31,
            minBytes = 20_000_000L,
            recommendedThreads = 2,
            note = "Offline zero-beep CPU STT (EN/ES/IT/PT, Apache-2.0, INT4 Zipformer2; no HF token)",
            downloadUrl = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-es-it-pt.tzf.gz",
            isGzip = true
        ),
        ModelSpec(
            id = "tinyasr_hi",
            label = "TinyASR Hindi Pack",
            relativePath = "tinyasr/hi-mr-ur.tzf",
            approxSizeMb = 30,
            minBytes = 20_000_000L,
            recommendedThreads = 2,
            note = "Offline zero-beep CPU STT (HI/MR/UR, 10.4% WER, Apache-2.0; no HF token)",
            downloadUrl = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/hi-mr-ur.tzf.gz",
            isGzip = true
        ),
        ModelSpec(
            id = "tinylid",
            label = "TinyLID (78-Lang ID)",
            relativePath = "tinyasr/tinylid.bin",
            approxSizeMb = 4,
            minBytes = 2_000_000L,
            recommendedThreads = 1,
            note = "Optional 4 MB spoken language detector for TinyASR (Apache-2.0; no HF token)",
            downloadUrl = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinylid.bin.gz",
            isGzip = true
        ),
        ModelSpec(
            id = "bloodshot",
            label = "Bloodshot Studio (v0.1.1)",
            relativePath = "bin/bloodshot",
            approxSizeMb = 10,
            minBytes = 1_000_000L,
            recommendedThreads = 2,
            note = "Code-first 3D/2D film studio (no linux-arm64 prebuilt yet; use paired PC/x64)"
        )
    )

    /** Ensures `~/.agents/models/{bin,neutts,ocria,tinyasr}` and `~/.agents/mcp` exist on first launch. */
    fun ensureDirectories(homeDir: File) {
        runCatching {
            File(homeDir, ".agents/models/bin").mkdirs()
            File(homeDir, ".agents/models/neutts").mkdirs()
            File(homeDir, ".agents/models/ocria").mkdirs()
            File(homeDir, ".agents/models/tinyasr").mkdirs()
            File(homeDir, ".agents/mcp").mkdirs()
        }
    }

    /** Safe default thread cap for Dimensity 7020 / 8-core mobile SoCs to prevent 120 Hz UI jitter. */
    fun recommendedMobileThreads(cpuCores: Int): Int = when {
        cpuCores >= 8 -> 2
        cpuCores >= 4 -> 2
        else -> 1
    }

    fun inspectAll(
        homeDir: File,
        freeSpaceMb: Long = (if (homeDir.exists()) homeDir.usableSpace else homeDir.parentFile?.usableSpace ?: 0L) / (1024L * 1024L)
    ): List<ModelState> {
        val modelsRoot = File(homeDir, ".agents/models")
        return SPECS.map { spec ->
            val f = File(modelsRoot, spec.relativePath)
            val exists = f.isFile && f.length() >= spec.minBytes
            val status = when {
                exists -> Status.READY
                freeSpaceMb in 1 until (spec.approxSizeMb * 2L + 250L) -> Status.LOW_STORAGE
                else -> Status.MISSING
            }
            ModelState(spec = spec, status = status, actualBytes = if (f.isFile) f.length() else 0L)
        }
    }

    fun summaryLine(homeDir: File): String {
        val states = inspectAll(homeDir)
        val ready = states.count { it.status == Status.READY }
        val threads = recommendedMobileThreads(Runtime.getRuntime().availableProcessors())
        return "Models: $ready/${states.size} ready · CPU cap: $threads thr"
    }

    fun installGuideText(homeDir: File): String {
        val root = File(homeDir, ".agents/models")
        return buildString {
            appendLine("AntiGem Pro optional models (${root.absolutePath}):")
            for (m in inspectAll(homeDir)) {
                appendLine("- [${m.status.name}] ${m.spec.label} (~${m.spec.approxSizeMb} MB, ${m.spec.recommendedThreads} thr)")
                appendLine("  ${File(root, m.spec.relativePath).absolutePath}")
            }
        }.trim()
    }
}
