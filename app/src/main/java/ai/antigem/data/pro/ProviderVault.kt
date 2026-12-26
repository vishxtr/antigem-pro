package ai.antigem.data.pro

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Unified local custom LLM provider vault (OpenAI-compatible, Anthropic-compatible, Ollama,
 * Google AI Studio, OpenRouter, Groq, etc.).
 *
 * Security rule: API keys are kept ONLY in app-private storage (`MODE_PRIVATE`, excluded from
 * Android Auto Backup / GitHubConfigSync) and are never written into `~/antipro-state/`.
 */
object ProviderVault {

    private const val PREFS = "antipro_provider_vault"
    private const val KEY_PROVIDERS = "providers"

    data class ProviderEntry(
        val id: String,
        val name: String,
        val baseUrl: String,
        val model: String,
        val hasApiKey: Boolean
    )

    private val lock = Any()
    private val _providers = MutableStateFlow<List<ProviderEntry>>(emptyList())
    val providers: StateFlow<List<ProviderEntry>> = _providers.asStateFlow()

    fun init(context: Context) = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_PROVIDERS, "[]")) }.getOrElse { JSONArray() }
        val out = ArrayList<ProviderEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").ifBlank { continue }
            out.add(
                ProviderEntry(
                    id = id,
                    name = o.optString("name", id),
                    baseUrl = o.optString("base_url"),
                    model = o.optString("model"),
                    hasApiKey = o.optString("api_key").isNotBlank()
                )
            )
        }
        _providers.value = out
    }

    fun save(context: Context, id: String, name: String, baseUrl: String, model: String, apiKey: String) = synchronized(lock) {
        val cleanId = id.trim().lowercase().replace(Regex("""[^a-z0-9_\-]"""), "_")
        require(cleanId.isNotBlank()) { "provider id is required" }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_PROVIDERS, "[]")) }.getOrElse { JSONArray() }
        val next = JSONArray()
        var replaced = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == cleanId) {
                val rawKey = apiKey.trim().ifBlank { KeystoreCrypto.decryptOrRaw(o.optString("api_key")) }
                next.put(
                    JSONObject()
                        .put("id", cleanId)
                        .put("name", name.ifBlank { cleanId })
                        .put("base_url", baseUrl.trim())
                        .put("model", model.trim())
                        .put("api_key", KeystoreCrypto.encryptOrPlain(rawKey))
                )
                replaced = true
            } else {
                next.put(o)
            }
        }
        if (!replaced) {
            next.put(
                JSONObject()
                    .put("id", cleanId)
                    .put("name", name.ifBlank { cleanId })
                    .put("base_url", baseUrl.trim())
                    .put("model", model.trim())
                    .put("api_key", KeystoreCrypto.encryptOrPlain(apiKey.trim()))
            )
        }
        prefs.edit().putString(KEY_PROVIDERS, next.toString()).apply()
        init(context)
    }

    fun delete(context: Context, id: String): Boolean = synchronized(lock) {
        val cleanId = id.trim().lowercase()
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_PROVIDERS, "[]")) }.getOrElse { JSONArray() }
        val next = JSONArray()
        var removed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == cleanId) removed = true else next.put(o)
        }
        if (removed) {
            prefs.edit().putString(KEY_PROVIDERS, next.toString()).apply()
            init(context)
        }
        removed
    }

    /** Generates a clean OpenCode-compatible provider JSON snippet (without logging the key in UI). */
    fun exportOpenCodeSnippet(homeDir: File, context: Context): Result<String> = runCatching {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_PROVIDERS, "[]")) }.getOrElse { JSONArray() }
        val providersObj = JSONObject()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").ifBlank { continue }
            val entry = JSONObject()
                .put("baseURL", o.optString("base_url"))
                .put("model", o.optString("model"))
            val plainKey = KeystoreCrypto.decryptOrRaw(o.optString("api_key"))
            if (plainKey.isNotBlank()) {
                entry.put("apiKey", plainKey)
            }
            providersObj.put(id, entry)
        }
        val targetDir = File(homeDir, ".config/opencode").apply { mkdirs() }
        val targetFile = File(targetDir, "antipro-providers.json")
        targetFile.writeText(providersObj.toString(2))
        runCatching { targetFile.setReadable(false, false); targetFile.setReadable(true, true) }
        "Synced ${arr.length()} provider(s) to ${targetFile.absolutePath}"
    }

    /** Exports owner-only (0600) provider config files for opencode, claude, codex, and dsh. */
    fun exportAllAgents(homeDir: File, context: Context): Result<String> = runCatching {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_PROVIDERS, "[]")) }.getOrElse { JSONArray() }
        if (arr.length() == 0) return@runCatching "No custom providers saved yet."

        // First export OpenCode JSON
        exportOpenCodeSnippet(homeDir, context).getOrThrow()

        // Use the first saved provider as default env snippet for claude/codex/dsh
        val first = arr.getJSONObject(0)
        val baseUrl = first.optString("base_url")
        val model = first.optString("model")
        val apiKey = KeystoreCrypto.decryptOrRaw(first.optString("api_key"))
        val envText = buildString {
            appendLine("# Generated by AntiGem Pro ProviderVault (0600, NOT synced to GitHub)")
            if (baseUrl.isNotBlank()) {
                appendLine("OPENAI_BASE_URL=\"$baseUrl\"")
                appendLine("ANTHROPIC_BASE_URL=\"$baseUrl\"")
            }
            if (model.isNotBlank()) appendLine("ANTIPRO_DEFAULT_MODEL=\"$model\"")
            if (apiKey.isNotBlank()) {
                appendLine("OPENAI_API_KEY=\"$apiKey\"")
                appendLine("ANTHROPIC_API_KEY=\"$apiKey\"")
                appendLine("DEEPSEEK_API_KEY=\"$apiKey\"")
            }
        }
        val targets = listOf(
            File(homeDir, ".claude/antipro-providers.env"),
            File(homeDir, ".codex/antipro-providers.env"),
            File(homeDir, ".dsh/antipro-providers.env")
        )
        for (f in targets) {
            f.parentFile?.mkdirs()
            f.writeText(envText)
            runCatching { f.setReadable(false, false); f.setReadable(true, true) }
            runCatching { f.setWritable(false, false); f.setWritable(true, true) }
        }
        "Synced ${arr.length()} provider(s) across opencode, claude, codex, and dsh (0600)."
    }

    /** Returns a decrypted Gemini / Google AI Studio BYOK key if one is saved in the vault. */
    fun findGeminiApiKey(context: Context): String? = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_PROVIDERS, "[]")) }.getOrElse { return@synchronized null }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").lowercase()
            val url = o.optString("base_url").lowercase()
            val name = o.optString("name").lowercase()
            if (id.contains("gemini") || id.contains("google") ||
                name.contains("gemini") || url.contains("generativelanguage.googleapis.com")
            ) {
                val plain = KeystoreCrypto.decryptOrRaw(o.optString("api_key")).trim()
                if (plain.isNotBlank()) return@synchronized plain
            }
        }
        null
    }
}
