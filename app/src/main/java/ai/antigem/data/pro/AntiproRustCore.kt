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
}

