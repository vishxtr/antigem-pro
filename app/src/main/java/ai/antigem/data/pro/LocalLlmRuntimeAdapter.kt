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
}
