package ai.antigem.data.pro

/**
 * Safe JNI wrapper around `libantipro_core.so` (Rust, `arm64-v8a`, ~335 KB stripped).
 * Automatically falls back to pure-Kotlin implementations when running on JVM unit tests,
 * x86 emulators, or if the native library fails to load — zero crashes ever.
 */
object AntiproRustCore {

    val loaded: Boolean = runCatching {
        System.loadLibrary("antipro_core")
        true
    }.getOrDefault(false)

    @JvmStatic private external fun nativeVersion(): String
    @JvmStatic private external fun nativeDiffUiTrees(prev: String, curr: String, maxLines: Int): String
    @JvmStatic private external fun nativeDigestBuildLog(raw: String, maxLines: Int): String
    @JvmStatic private external fun nativeRedactSensitive(input: String): String
    @JvmStatic private external fun nativeMemoryScore(query: String, text: String): Int
    @JvmStatic private external fun nativeOutlineCode(content: String, maxSymbols: Int): String
    @JvmStatic private external fun nativeOutlineRepo(rootDir: String, filter: String, maxFiles: Int, maxSymbols: Int): String
    @JvmStatic private external fun nativeTrimToolOutput(raw: String, maxChars: Int): String
    @JvmStatic private external fun nativeCompressCommandOutput(command: String, raw: String, maxChars: Int): String
    @JvmStatic private external fun nativeScanAndRedactOutbound(input: String): String
    @JvmStatic private external fun nativeBatchScoreMemory(query: String, linesTsv: String, maxResults: Int): String
    @JvmStatic private external fun nativeHasDevanagari(text: String): Boolean
    @JvmStatic private external fun nativeCleanSpeechText(raw: String): String
    @JvmStatic private external fun nativeComputePcmRmsZcr(samples: ShortArray, count: Int): Long
    @JvmStatic private external fun nativeSplitFastStart(text: String, firstCap: Int, nextCap: Int): String
    @JvmStatic private external fun nativeIndexCodeDir(rootDir: String, maxFiles: Int, maxFileBytes: Long): String
    @JvmStatic private external fun nativePcm16ToFloatAndRms(src: ShortArray, dst: FloatArray, count: Int): Float
    @JvmStatic private external fun nativePcm16ToFloatGainAndRms(src: ShortArray, dst: FloatArray, count: Int, gain: Float): Float
    @JvmStatic private external fun nativeDistillHtml(html: String, maxChars: Int): String
    @JvmStatic private external fun nativeGuardEvalCommand(command: String): String
    @JvmStatic private external fun nativeGuardCheckPath(rawPath: String, workspaceRoot: String, isWrite: Boolean, profile: String): String

    fun version(): String =
        if (!loaded) "kotlin-fallback" else runCatching { nativeVersion() }.getOrDefault("kotlin-fallback")

    fun diffUiTreesOrNull(prev: String, curr: String, maxLines: Int = 80): String? =
        if (!loaded) null else runCatching { nativeDiffUiTrees(prev, curr, maxLines) }.getOrNull()

    fun digestBuildLogOrNull(raw: String, maxLines: Int = 35): String? =
        if (!loaded) null else runCatching { nativeDigestBuildLog(raw, maxLines) }.getOrNull()

    fun redactSensitiveOrNull(input: String): String? =
        if (!loaded) null else runCatching { nativeRedactSensitive(input) }.getOrNull()

    fun memoryScoreOrNull(query: String, text: String): Int? =
        if (!loaded) null else runCatching { nativeMemoryScore(query, text) }.getOrNull()

    fun outlineCodeOrNull(content: String, maxSymbols: Int = 25): String? =
        if (!loaded) null else runCatching { nativeOutlineCode(content, maxSymbols) }.getOrNull()

    fun outlineRepoOrNull(rootDir: String, filter: String = "", maxFiles: Int = 60, maxSymbols: Int = 25): String? =
        if (!loaded) null else runCatching { nativeOutlineRepo(rootDir, filter, maxFiles, maxSymbols) }.getOrNull()

    fun trimToolOutputOrNull(raw: String, maxChars: Int = 24_000): String? =
        if (!loaded) null else runCatching { nativeTrimToolOutput(raw, maxChars) }.getOrNull()

    fun compressCommandOutputOrNull(command: String, raw: String, maxChars: Int = 16_000): String? =
        if (!loaded) null else runCatching { nativeCompressCommandOutput(command, raw, maxChars) }.getOrNull()

    fun scanAndRedactOutboundOrNull(input: String): String? =
        if (!loaded) null else runCatching { nativeScanAndRedactOutbound(input) }.getOrNull()

    fun batchScoreMemoryOrNull(query: String, linesTsv: String, maxResults: Int = 12): String? =
        if (!loaded) null else runCatching { nativeBatchScoreMemory(query, linesTsv, maxResults) }.getOrNull()

    fun hasDevanagariOrNull(text: String): Boolean? =
        if (!loaded) null else runCatching { nativeHasDevanagari(text) }.getOrNull()

    fun cleanSpeechTextOrNull(raw: String): String? =
        if (!loaded) null else runCatching { nativeCleanSpeechText(raw) }.getOrNull()

    /**
     * Zero-allocation single-pass PCM16 RMS + ZCR via Rust.
     * Returns packed `Long` (lower 32 bits = rms float bits, upper 32 bits = zcr float bits),
     * or `null` when running on JVM fallback.
     */
    fun computePcmRmsZcrOrNull(samples: ShortArray, count: Int): Long? {
        if (!loaded || count <= 0 || count > samples.size) return null
        return runCatching { nativeComputePcmRmsZcr(samples, count) }.getOrNull()
    }

    /** UTF-8-safe fast-start TTS chunk splitter via Rust (`\u001E`-delimited). */
    fun splitFastStartOrNull(text: String, firstCap: Int = 64, nextCap: Int = 240): List<String>? {
        if (!loaded) return null
        return runCatching {
            val joined = nativeSplitFastStart(text, firstCap, nextCap)
            if (joined.isEmpty()) emptyList() else joined.split('\u001E').filter { it.isNotEmpty() }
        }.getOrNull()
    }

    /** Zero-regex recursive code-graph indexer via Rust returning compact TSV. */
    fun indexCodeDirOrNull(rootDir: String, maxFiles: Int = 500, maxFileBytes: Long = 256_000L): String? {
        if (!loaded) return null
        return runCatching { nativeIndexCodeDir(rootDir, maxFiles, maxFileBytes) }.getOrNull()
    }

    /** Single-pass native PCM16 -> normalized Float32 + RMS (avoids two Kotlin loops per 40 ms frame). */
    fun pcm16ToFloatAndRmsOrNull(src: ShortArray, dst: FloatArray, count: Int): Float? {
        if (!loaded || count <= 0 || count > src.size || count > dst.size) return null
        return runCatching { nativePcm16ToFloatAndRms(src, dst, count) }.getOrNull()
    }

    /** Single-pass native PCM16 -> soft-clipped gain-boosted Float32 + RMS. */
    fun pcm16ToFloatGainAndRmsOrNull(src: ShortArray, dst: FloatArray, count: Int, gain: Float): Float? {
        if (!loaded || count <= 0 || count > src.size || count > dst.size) return null
        val safeGain = if (gain.isFinite()) gain.coerceIn(0.5f, 4.0f) else 1.0f
        return runCatching { nativePcm16ToFloatGainAndRms(src, dst, count, safeGain) }.getOrNull()
    }

    /** Fast single-pass native HTML -> compact Markdown distiller (< 2 ms, zero paid APIs). */
    fun distillHtmlOrNull(html: String, maxChars: Int = 8_000): String? {
        if (!loaded || html.isEmpty()) return null
        return runCatching { nativeDistillHtml(html, maxChars.coerceIn(64, 50_000)) }.getOrNull()
    }

    /** Sub-millisecond native Rust `antipro-guard` command risk check (falls back to Kotlin on JVM). */
    fun guardEvalCommandOrNull(command: String): String? {
        if (!loaded) return null
        return runCatching { nativeGuardEvalCommand(command) }.getOrNull()
    }

    /** Sub-millisecond native Rust `antipro-guard` path traversal & profile check. */
    fun guardCheckPathOrNull(rawPath: String, workspaceRoot: String, isWrite: Boolean, profile: String): String? {
        if (!loaded) return null
        return runCatching { nativeGuardCheckPath(rawPath, workspaceRoot, isWrite, profile) }.getOrNull()
    }
}

