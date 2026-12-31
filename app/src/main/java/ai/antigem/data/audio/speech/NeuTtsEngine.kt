package ai.antigem.data.audio.speech

import ai.antigem.data.pro.LocalModelRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * On-device NeuTTS Mini 1 engine wrapper (Neuphonic ggml C/CLI runtime + Q8_0 GGUF weights).
 *
 * Files live under `~/.agents/models/neutts/` so the base APK stays lean:
 * - `neutts-backbone-q8_0.gguf` (~52 MB, gated HF download)
 * - `neutts-decoder-q8_0.gguf` (~24 MB, gated HF download)
 * - `neutts-data/` (text front-end data built with the runtime)
 * - `voices/<id>.mtv` (22 built-in voices, ~80–100 KB each)
 * - `~/.agents/models/bin/neutts` (optional arm64 CLI binary built from `neuphonic/neutts/runtime`)
 *
 * All synthesis runs offline with CPU threads capped via [LocalModelRegistry.recommendedMobileThreads]
 * (2 threads on 8-core phones like Moto G54 5G so 120 Hz UI remains smooth).
 */
object NeuTtsEngine {

    const val MODEL_ID = "neutts-mini-1"
    const val DEFAULT_VOICE_ID = "amelia"
    const val DEFAULT_LANGUAGE = "en"
    const val BACKBONE_FILE = "neutts-backbone-q8_0.gguf"
    const val DECODER_FILE = "neutts-decoder-q8_0.gguf"
    const val BACKBONE_WEIGHT_MB = 52
    const val DECODER_WEIGHT_MB = 24
    /** Safe per-call char cap so synthesis stays comfortably under NeuTTS Mini 1's 30 s limit. */
    const val MAX_CHUNK_CHARS = 320
    private const val MIN_BACKBONE_BYTES = 10_000_000L
    private const val MIN_DECODER_BYTES = 5_000_000L
    private const val MAX_SYNTH_SECONDS = 45L
    private const val MAX_WAV_BYTES = 12 * 1024 * 1024

    /** Clamps playback speed safely so NaN/Infinity/zero never crash MediaPlayer. */
    fun safeSpeed(speed: Float): Float =
        if (!speed.isFinite()) 1.0f else speed.coerceIn(0.5f, 2.0f)

    /**
     * Detects Devanagari script (Hindi/Marathi/Sanskrit/Nepali). NeuTTS Mini 1 does not yet
     * support Hindi, so Jarvis automatically routes Devanagari chunks to Android TTS.
     */
    fun containsDevanagari(text: String): Boolean =
        ai.antigem.data.pro.AntiproRustCore.hasDevanagariOrNull(text) ?: text.any { ch ->
            val code = ch.code
            code in 0x0900..0x097F || code in 0xA8E0..0xA8FF
        }

    /** Scales CPU threads down when the device reports moderate/severe thermal throttling. */
    fun recommendedThreadsForThermal(cpuCores: Int, thermalStatus: Int): Int {
        val base = LocalModelRegistry.recommendedMobileThreads(cpuCores)
        return if (thermalStatus >= 2) 1 else base
    }

    /** Verifies [target] resolves strictly inside [parentDir] (blocks symlink / traversal escapes). */
    fun isPathInsideDir(target: File, parentDir: File): Boolean = runCatching {
        val parentPath = parentDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
        target.canonicalPath.startsWith(parentPath)
    }.getOrDefault(false)

    /** Byte-weighted combined download progress (0..100) for backbone (52 MB) + decoder (24 MB). */
    fun combinedDownloadPercent(backbonePercent: Int, decoderPercent: Int): Int {
        val bb = backbonePercent.coerceIn(0, 100)
        val dec = decoderPercent.coerceIn(0, 100)
        val totalWeight = BACKBONE_WEIGHT_MB + DECODER_WEIGHT_MB
        return ((bb * BACKBONE_WEIGHT_MB + dec * DECODER_WEIGHT_MB) / totalWeight).coerceIn(0, 100)
    }

    /** Basic RIFF/WAVE header check so corrupt/empty output is rejected cleanly. */
    fun isValidWav(bytes: ByteArray): Boolean {
        if (bytes.size <= 44) return false
        return bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()
    }

    /**
     * Splits [text] into NeuTTS-safe chunks (<= [maxChars]) at sentence or word boundaries,
     * preserving Unicode surrogate pairs.
     */
    fun splitForNeuTts(text: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
        val cap = maxChars.coerceAtLeast(32)
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= cap) return listOf(clean)
        val out = ArrayList<String>()
        var start = 0
        while (start < clean.length) {
            var end = minOf(start + cap, clean.length)
            if (end < clean.length) {
                val sentence = clean.lastIndexOfAny(charArrayOf('.', '!', '?', '。', '！', '？', '।'), end - 1)
                val space = clean.lastIndexOf(' ', end)
                when {
                    sentence >= start + cap / 3 -> end = sentence + 1
                    space > start + cap / 3 -> end = space
                    clean[end].isLowSurrogate() -> end--
                }
            }
            val piece = clean.substring(start, end).trim()
            if (piece.isNotEmpty()) out.add(piece)
            start = end
            while (start < clean.length && clean[start].isWhitespace()) start++
        }
        return out
    }

    /**
     * Splits [text] with a short first chunk ([firstChunkChars], ~4-8 words) so TTS starts
     * narrating almost immediately, followed by balanced sentence chunks ([nextChunkChars])
     * that synthesize in parallel while the previous chunk plays.
     */
    fun splitForFastStart(
        text: String,
        firstChunkChars: Int = 64,
        nextChunkChars: Int = 240
    ): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        val firstCap = firstChunkChars.coerceAtLeast(24)
        val nextCap = nextChunkChars.coerceAtLeast(64)
        ai.antigem.data.pro.AntiproRustCore.splitFastStartOrNull(clean, firstCap, nextCap)?.let { return it }
        if (clean.length <= firstCap) return listOf(clean)

        var firstEnd = minOf(firstCap, clean.length)
        if (firstEnd < clean.length) {
            val sentence = clean.lastIndexOfAny(charArrayOf('.', '!', '?', '。', '！', '？', '।'), firstEnd - 1)
            val clause = clean.lastIndexOfAny(charArrayOf(',', ';', ':', '—', '–'), firstEnd - 1)
            val space = clean.lastIndexOf(' ', firstEnd)
            when {
                sentence >= 12 -> firstEnd = sentence + 1
                clause >= 18 -> firstEnd = clause + 1
                space >= 12 -> firstEnd = space
                clean[firstEnd].isLowSurrogate() -> firstEnd--
            }
        }
        val first = clean.substring(0, firstEnd).trim()
        var restStart = firstEnd
        while (restStart < clean.length && clean[restStart].isWhitespace()) restStart++
        if (restStart >= clean.length) return if (first.isNotEmpty()) listOf(first) else emptyList()

        val tail = splitForNeuTts(clean.substring(restStart), nextCap)
        return if (first.isNotEmpty()) listOf(first) + tail else tail
    }

    data class BuiltinVoice(
        val id: String,
        val displayName: String,
        val language: String,
        val transcript: String
    )

    data class Status(
        val backboneReady: Boolean,
        val decoderReady: Boolean,
        val runtimeReady: Boolean,
        val dataDirReady: Boolean,
        val backboneBytes: Long,
        val decoderBytes: Long,
        val modelsDir: String,
        val cliPath: String,
        val recommendedThreads: Int
    ) {
        val weightsReady: Boolean get() = backboneReady && decoderReady
        val isFullyReady: Boolean get() = weightsReady && runtimeReady

        val summary: String
            get() = when {
                isFullyReady -> "Ready (offline · $recommendedThreads thr)"
                !backboneReady && !decoderReady -> "Models missing (~76 MB total)"
                !backboneReady -> "Backbone missing (~52 MB)"
                !decoderReady -> "Decoder missing (~24 MB)"
                !runtimeReady -> "Weights ready · runtime binary missing"
                else -> "Setup incomplete"
            }
    }

    /** The 9 languages (+ en-GB) supported by NeuTTS Mini 1. */
    val SUPPORTED_LANGUAGES: List<String> = listOf(
        "en", "en-GB", "fr", "de", "es", "pt", "it", "ko", "zh", "ja"
    )

    /** Built-in voices from `neuphonic/neutts` (`neutts/voices/voices.json`). */
    val BUILTIN_VOICES: List<BuiltinVoice> = listOf(
        BuiltinVoice("amelia", "Amelia", "en", "It is part of the National Underground Railroad Network"),
        BuiltinVoice("oscar", "Oscar", "en", "Bitcoin mining can be done with graphics cards"),
        BuiltinVoice("jonas", "Jonas", "de", "jeden, vom König bis zum einfachen Bürger."),
        BuiltinVoice("lena", "Lena", "de", "Partikeln – Neutronen und Protonen."),
        BuiltinVoice("felix", "Felix", "de", "Man darf gespannt sein, was aus der Tastatur werden wird, wenn etwas"),
        BuiltinVoice("lucia", "Lucia", "es", "en las aves que todavía las asemejan a los dinosaurios."),
        BuiltinVoice("carmen", "Carmen", "es", "Un ejemplo es visitar, tomar fotografías"),
        BuiltinVoice("diego", "Diego", "es", "Sus adeptos se proponen adoptar ciertas formas de vida"),
        BuiltinVoice("camille", "Camille", "fr", "Il peut être tiré en fil fin, qui peut être tordu"),
        BuiltinVoice("chloe", "Chloe", "fr", "Il peut être tiré en fil fin, qui peut être tordu et tressé."),
        BuiltinVoice("louis", "Louis", "fr", "très vivante des penchants spirituels de Muhammad."),
        BuiltinVoice("giulia", "Giulia", "it", "Il termine acaro è usato formalmente dagli entomologi"),
        BuiltinVoice("marco", "Marco", "it", "gli studenti possono accedere alle informazioni in qualsiasi momento."),
        BuiltinVoice("haruka", "Haruka", "ja", "この共鳴では、磁場と電波の作用で"),
        BuiltinVoice("kenji", "Kenji", "ja", "昆虫という呼称を正式な意味で使用しています。"),
        BuiltinVoice("minji", "Minji", "ko", "잠수함은 물밑에서 움직이도록 설계된 배이며,"),
        BuiltinVoice("junho", "Junho", "ko", "이십 세기의 연구에 따르면 숨겨지거나 나타나는 두 가지 유전적"),
        BuiltinVoice("rafael", "Rafael", "pt", "quilômetros de espessura no lado visível"),
        BuiltinVoice("beatriz", "Beatriz", "pt", "pode decidir que criar um bebê não é do interesse deles,"),
        BuiltinVoice("wei", "Wei", "zh", "原子如此微小,以至于这句话末尾的句号处可以"),
        BuiltinVoice("mei", "Mei", "zh", "薄墙不可能长时间抵抗得住一次坚决的"),
        BuiltinVoice("hao", "Hao", "zh", "土耳其三面环海：西面是爱琴海，北面是黑海")
    )

    fun modelsDir(homeDir: File): File = File(homeDir, ".agents/models/neutts")
    fun voicesDir(homeDir: File): File = File(modelsDir(homeDir), "voices")
    fun dataDir(homeDir: File): File = File(modelsDir(homeDir), "neutts-data")
    fun backboneFile(homeDir: File): File = File(modelsDir(homeDir), BACKBONE_FILE)
    fun decoderFile(homeDir: File): File = File(modelsDir(homeDir), DECODER_FILE)
    fun cliBinary(homeDir: File): File = File(homeDir, ".agents/models/bin/neutts")

    @Volatile private var voicesExtractedFor: String = ""
    @Volatile private var dataExtractedFor: String = ""

    /** Copies bundled `.mtv` voice files from `assets/neutts/voices/` into `~/.agents/models/neutts/voices/`. */
    fun ensureBuiltinVoices(context: android.content.Context, homeDir: File): Int {
        val dir = voicesDir(homeDir)
        val key = dir.absolutePath
        if (voicesExtractedFor == key && dir.isDirectory) return 0
        val copied = copyAssetDir(context, "neutts/voices", dir)
        if (dir.isDirectory && (dir.list()?.isNotEmpty() == true)) {
            voicesExtractedFor = key
        }
        return copied
    }

    /** Copies bundled `neutts-data/` text front-end files from APK assets if present. */
    fun ensureDataAssets(context: android.content.Context, homeDir: File): Int {
        val dir = dataDir(homeDir)
        val key = dir.absolutePath
        if (dataExtractedFor == key && dir.isDirectory) return 0
        val copied = copyAssetDir(context, "neutts-data", dir)
        if (dir.isDirectory && (dir.list()?.isNotEmpty() == true)) {
            dataExtractedFor = key
        }
        return copied
    }

    private fun copyAssetDir(context: android.content.Context, assetDir: String, destDir: File): Int {
        val entries = runCatching { context.assets.list(assetDir) }.getOrNull() ?: return 0
        if (entries.isEmpty()) return 0
        destDir.mkdirs()
        var copied = 0
        for (name in entries) {
            val childAsset = "$assetDir/$name"
            val childDest = File(destDir, name)
            val sub = runCatching { context.assets.list(childAsset) }.getOrNull()
            if (!sub.isNullOrEmpty()) {
                copied += copyAssetDir(context, childAsset, childDest)
            } else if (!childDest.isFile || childDest.length() == 0L) {
                runCatching {
                    context.assets.open(childAsset).use { input ->
                        childDest.outputStream().use { output -> input.copyTo(output) }
                    }
                    copied++
                }
            }
        }
        return copied
    }

    fun normalizeLanguage(tag: String?): String {
        val clean = tag?.trim().orEmpty()
        if (clean.isEmpty()) return DEFAULT_LANGUAGE
        if (clean.equals("en-GB", ignoreCase = true) || clean.equals("en_GB", ignoreCase = true)) return "en-GB"
        val primary = clean.substringBefore('-').substringBefore('_').lowercase()
        return if (primary in SUPPORTED_LANGUAGES) primary else DEFAULT_LANGUAGE
    }

    fun resolveVoice(voiceId: String?, language: String?): BuiltinVoice {
        val id = voiceId?.trim()?.lowercase().orEmpty()
        if (id.isNotEmpty()) {
            BUILTIN_VOICES.firstOrNull { it.id == id }?.let { return it }
        }
        val lang = normalizeLanguage(language).substringBefore('-')
        return BUILTIN_VOICES.firstOrNull { it.language == lang }
            ?: BUILTIN_VOICES.first()
    }

    fun status(homeDir: File): Status {
        val bb = backboneFile(homeDir)
        val dec = decoderFile(homeDir)
        val cli = cliBinary(homeDir)
        val data = dataDir(homeDir)
        val bbBytes = if (bb.isFile) bb.length() else 0L
        val decBytes = if (dec.isFile) dec.length() else 0L
        val threads = ai.antigem.data.pro.ThermalGovernor.recommendedThreads(Runtime.getRuntime().availableProcessors())
        val jniReady = NeuTtsJni.available
        return Status(
            backboneReady = bbBytes >= MIN_BACKBONE_BYTES,
            decoderReady = decBytes >= MIN_DECODER_BYTES,
            runtimeReady = jniReady || (cli.isFile && cli.canExecute()),
            dataDirReady = data.isDirectory && (data.list()?.isNotEmpty() == true),
            backboneBytes = bbBytes,
            decoderBytes = decBytes,
            modelsDir = modelsDir(homeDir).absolutePath,
            cliPath = if (jniReady) "jni:libneutts.so" else cli.absolutePath,
            recommendedThreads = threads
        )
    }

    /**
     * Synthesizes [text] into 24 kHz mono WAV bytes using in-process JNI (`libneutts.so`) when
     * bundled, falling back to the local NeuTTS CLI runtime.
     * Throws [SpeechFailure] with [SpeechProblem.NEUTTS] if models or runtime are missing or fail.
     */
    internal suspend fun synthesizeWav(
        homeDir: File,
        text: String,
        voiceId: String = "",
        language: String = "",
        cacheDir: File? = null
    ): ByteArray = withContext(Dispatchers.IO) {
        val rawText = text.trim()
        if (rawText.isEmpty()) throw SpeechFailure(SpeechProblem.AUDIO)
        // Guard against neutts.cpp treating a leading '@' as a file path via arg_text().
        val safeText = if (rawText.startsWith("@")) " $rawText" else rawText

        val st = status(homeDir)
        if (!st.isFullyReady) {
            throw SpeechFailure(SpeechProblem.NEUTTS)
        }

        val models = modelsDir(homeDir)
        val bb = backboneFile(homeDir)
        val dec = decoderFile(homeDir)
        val voice = resolveVoice(voiceId, language)
        val lang = normalizeLanguage(language.ifBlank { voice.language })
        val voiceFile = File(voicesDir(homeDir), "${voice.id}.mtv")
        if (!voiceFile.isFile) {
            throw SpeechFailure(SpeechProblem.VOICE)
        }
        if (!isPathInsideDir(bb, models) ||
            !isPathInsideDir(dec, models) ||
            !isPathInsideDir(voiceFile, models)
        ) {
            throw SpeechFailure(SpeechProblem.NEUTTS)
        }

        // Fast path: in-process JNI with persistent model & cached voice (~48 ms first audio).
        if (NeuTtsJni.available) {
            val jniWav = NeuTtsJni.synthesizeWav(
                backbone = bb,
                decoder = dec,
                dataDir = dataDir(homeDir).takeIf { st.dataDirReady },
                voiceFile = voiceFile,
                voiceText = voice.transcript,
                voiceLang = voice.language,
                text = rawText,
                lang = lang,
                nThreads = st.recommendedThreads
            )
            if (jniWav != null && isValidWav(jniWav)) return@withContext jniWav
        }

        val cli = cliBinary(homeDir)
        val binDir = File(homeDir, ".agents/models/bin")
        if (!cli.isFile || !cli.canExecute() || !isPathInsideDir(cli, binDir)) {
            throw SpeechFailure(SpeechProblem.NEUTTS)
        }

        val outDir = cacheDir?.takeIf { it.exists() || it.mkdirs() } ?: models
        val outWav = File.createTempFile("neutts_", ".wav", outDir)
        try {
            val args = buildList {
                add(cli.absolutePath)
                add("--backbone"); add(bb.absolutePath)
                add("--decoder"); add(dec.absolutePath)
                add("--voice"); add(voiceFile.absolutePath)
                add("--voice-text"); add(voice.transcript)
                add("--voice-lang"); add(voice.language)
                add("--lang"); add(lang)
                add("--text"); add(safeText)
                add("--threads"); add(st.recommendedThreads.toString())
                if (st.dataDirReady) {
                    add("--data"); add(dataDir(homeDir).absolutePath)
                }
                add("--out"); add(outWav.absolutePath)
            }
            val pb = ProcessBuilder(args)
                .redirectErrorStream(true)
            pb.environment()["NEUTTS_TELEMETRY"] = "0"
            pb.environment()["DO_NOT_TRACK"] = "1"

            val proc = pb.start()
            // Drain merged stdout/stderr so verbose CLI logs can never deadlock the 64 KB pipe buffer.
            val drainThread = Thread {
                runCatching {
                    val buf = ByteArray(4096)
                    proc.inputStream.use { stream ->
                        while (stream.read(buf) > 0) { /* discard */ }
                    }
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(MAX_SYNTH_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                drainThread.join(250)
                throw SpeechFailure(SpeechProblem.NEUTTS)
            }
            drainThread.join(500)
            if (proc.exitValue() != 0 || !outWav.isFile || outWav.length() <= 44L || outWav.length() > MAX_WAV_BYTES) {
                throw SpeechFailure(SpeechProblem.NEUTTS)
            }
            val wav = outWav.readBytes()
            if (!isValidWav(wav)) {
                throw SpeechFailure(SpeechProblem.AUDIO)
            }
            wav
        } catch (e: SpeechFailure) {
            throw e
        } catch (_: Exception) {
            throw SpeechFailure(SpeechProblem.NEUTTS)
        } finally {
            outWav.delete()
        }
    }
}
