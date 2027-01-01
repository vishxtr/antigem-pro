package ai.antigem.data.pro

import java.io.File

/**
 * Unified local on-device LLM runtime adapter (`llama.cpp` / `LiteRT-LM` / `edge-llm-bench` pattern).
 *
 * ZERO model weights are bundled in the APK (keeps APK ~52 MB under GitHub's 100 MB limit).
 * Recommends RAM- and thermal-safe quantized models for Moto G54 5G (`Dimensity 7020`, `12 GB RAM`,
 * CPU/NEON `arm64-v8a`, no Hexagon NPU) and checks on-demand availability under `~/.agents/models/`.
 */
object LocalLlmRuntimeAdapter {

    enum class Backend(val id: String) {
        LLAMA_CPP_CPU("llama.cpp-cpu"),
        LITERT_LM("litert-lm"),
        OLLAMA_LOCAL("ollama-local")
    }

    data class ModelSpec(
        val id: String,
        val displayName: String,
        val backend: Backend,
        val fileName: String,
        val approxSizeMb: Int,
        val recommendedMinRamMb: Int,
        val supportsHindi: Boolean,
        val notes: String
    )

    data class RuntimeStatus(
        val availableModels: List<ModelSpec>,
        val recommendedModel: ModelSpec,
        val installedFiles: List<String>
    )

    val CATALOG: List<ModelSpec> = listOf(
        ModelSpec(
            id = "qwen2.5-1.5b-q4",
            displayName = "Qwen 2.5 1.5B Instruct (Q4_K_M)",
            backend = Backend.LLAMA_CPP_CPU,
            fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            approxSizeMb = 980,
            recommendedMinRamMb = 4096,
            supportsHindi = true,
            notes = "Fastest offline Tier-0 brain for Dimensity 7020 CPU."
        ),
        ModelSpec(
            id = "gemma-2-2b-litert",
            displayName = "Gemma 2 2B IT (LiteRT-LM INT4)",
            backend = Backend.LITERT_LM,
            fileName = "gemma-2-2b-it-int4.task",
            approxSizeMb = 1350,
            recommendedMinRamMb = 6144,
            supportsHindi = true,
            notes = "Optimized Android arm64 edge runtime via Google LiteRT-LM."
        ),
        ModelSpec(
            id = "gemma-4-e2b-litert",
            displayName = "Gemma 4 E2B (LiteRT-LM)",
            backend = Backend.LITERT_LM,
            fileName = "gemma-4-e2b-litert.task",
            approxSizeMb = 1500,
            recommendedMinRamMb = 8192,
            supportsHindi = true,
            notes = "Recommended 2026 edge model: lower RAM/TTFT via mmap embeddings + native tool calling."
        ),
        ModelSpec(
            id = "embedding-gemma-2-int8",
            displayName = "EmbeddingGemma 2 (Local RAG)",
            backend = Backend.LITERT_LM,
            fileName = "embedding-gemma-2-int8.tflite",
            approxSizeMb = 320,
            recommendedMinRamMb = 4096,
            supportsHindi = true,
            notes = "Offline semantic search embeddings for TemporalMemoryGraph & notes (zero cloud API)."
        ),
        ModelSpec(
            id = "qwen2.5-3b-q4",
            displayName = "Qwen 2.5 3B Instruct (Q4_K_M)",
            backend = Backend.LLAMA_CPP_CPU,
            fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
            approxSizeMb = 1950,
            recommendedMinRamMb = 8192,
            supportsHindi = true,
            notes = "Higher reasoning accuracy for 12 GB RAM devices; slightly warmer."
        )
    )

    fun modelsDir(homeDir: File): File = File(homeDir, ".agents/models")

    fun recommendForRam(totalRamMb: Int, preferHindi: Boolean = true): ModelSpec {
        val eligible = CATALOG.filter { it.recommendedMinRamMb <= totalRamMb && (!preferHindi || it.supportsHindi) }
        return eligible.maxByOrNull { it.approxSizeMb } ?: CATALOG.first()
    }

    fun inspect(homeDir: File, totalRamMb: Int = 12288): RuntimeStatus {
        val dir = modelsDir(homeDir)
        val files = if (dir.isDirectory) {
            dir.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
        } else emptyList()
        return RuntimeStatus(
            availableModels = CATALOG,
            recommendedModel = recommendForRam(totalRamMb),
            installedFiles = files.sorted()
        )
    }

    fun isModelInstalled(homeDir: File, spec: ModelSpec): Boolean =
        File(modelsDir(homeDir), spec.fileName).let { it.isFile && it.length() > 1024L * 1024L }

    /** Computes lowercase hex SHA-256 for any local model file. */
    fun sha256Of(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String?): Boolean {
        val want = expectedHex?.trim()?.lowercase().orEmpty()
        if (want.isEmpty()) return file.isFile && file.length() > 0L
        if (!file.isFile) return false
        return sha256Of(file).equals(want, ignoreCase = true)
    }

    /**
     * Resumable HTTP downloader for on-demand local LLM weights under `~/.agents/models/`.
     * Uses `<file>.part` + HTTP `Range: bytes=<offset>-` and verifies optional SHA-256 before
     * atomically moving into place (keeps the APK ~52 MB).
     */
    fun downloadModelWithResume(
        homeDir: File,
        spec: ModelSpec,
        downloadUrl: String,
        expectedSha256: String? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = runCatching {
        require(downloadUrl.startsWith("https://")) { "Only https:// model URLs are allowed." }
        val dir = modelsDir(homeDir).apply { mkdirs() }
        val target = File(dir, spec.fileName)
        if (target.isFile && verifySha256(target, expectedSha256)) return@runCatching target

        val part = File(dir, "${spec.fileName}.part")
        val existingBytes = if (part.isFile) part.length() else 0L
        val conn = (java.net.URL(downloadUrl).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "AntiGemPro-ModelDownloader/1.0")
            if (existingBytes > 0L) setRequestProperty("Range", "bytes=$existingBytes-")
        }
        try {
            val code = conn.responseCode
            val resume = code == 206 && existingBytes > 0L
            if (code !in 200..299 && code != 206) {
                throw IllegalStateException("Model download failed: HTTP $code")
            }
            val contentLen = conn.contentLengthLong
            val total = when {
                resume && contentLen > 0L -> existingBytes + contentLen
                contentLen > 0L -> contentLen
                else -> -1L
            }
            var downloaded = if (resume) existingBytes else 0L
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, resume).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        onProgress(downloaded, total)
                    }
                    output.flush()
                }
            }
        } finally {
            conn.disconnect()
        }

        if (!verifySha256(part, expectedSha256)) {
            part.delete()
            throw IllegalStateException("SHA-256 verification failed for ${spec.fileName}")
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        target
    }
}
