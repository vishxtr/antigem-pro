package ai.antigem.data.pro

/**
 * Curated 1-tap `ProviderVault` presets (templates only — zero hardcoded API keys).
 * Includes Groq Whisper (zero-beep STT), Gemini Live (BYOK WSS), DeepSeek Flash,
 * Kimi/Moonshot, and OpenRouter.
 */
object ProviderVaultPresets {

    data class Preset(
        val id: String,
        val name: String,
        val baseUrl: String,
        val model: String,
        val purpose: String
    )

    val ALL = listOf(
        Preset(
            id = "groq_whisper",
            name = "Groq Whisper STT",
            baseUrl = "https://api.groq.com/openai/v1",
            model = "whisper-large-v3-turbo",
            purpose = "Zero-beep fast voice transcription"
        ),
        Preset(
            id = "gemini_live",
            name = "Gemini Live (BYOK WSS)",
            baseUrl = "https://generativelanguage.googleapis.com",
            model = "models/gemini-2.0-flash-exp",
            purpose = "Full-duplex low-bandwidth voice"
        ),
        Preset(
            id = "deepseek_flash",
            name = "DeepSeek Flash",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-chat",
            purpose = "Low-cost fast coding/reasoning"
        ),
        Preset(
            id = "kimi_moonshot",
            name = "Kimi (Moonshot)",
            baseUrl = "https://api.moonshot.cn/v1",
            model = "moonshot-v1-8k",
            purpose = "Coding & long-context assistant"
        ),
        Preset(
            id = "openrouter",
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            model = "auto",
            purpose = "Unified fallback router"
        )
    )

    fun findById(id: String): Preset? {
        val key = id.trim().lowercase()
        return ALL.firstOrNull { it.id.equals(key, ignoreCase = true) }
    }
}
