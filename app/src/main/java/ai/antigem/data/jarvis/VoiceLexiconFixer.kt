package ai.antigem.data.jarvis

import org.json.JSONObject
import java.io.File

/**
 * Pure-Kotlin tech & coding speech-to-text post-processor that automatically corrects
 * common mishears (e.g., "open code" -> "opencode", "anti gravity" -> "Antigravity",
 * "get status" -> "git status") before sending voice transcripts to agents.
 * User-editable rules persist at `~/.agents/voice/lexicon.json`.
 */
object VoiceLexiconFixer {

    private val defaultRules: LinkedHashMap<String, String> = linkedMapOf(
        "anti gem pro" to "AntiGem Pro",
        "anti-gem pro" to "AntiGem Pro",
        "anti gem" to "AntiGem",
        "anti-gem" to "AntiGem",
        "anti pro" to "AntiGem Pro",
        "anti gravity" to "Antigravity",
        "antigravity" to "Antigravity",
        "open code" to "opencode",
        "open-code" to "opencode",
        "cloud code" to "claude",
        "claud code" to "claude",
        "deep seek" to "deepseek",
        "get status" to "git status",
        "get diff" to "git diff",
        "get commit" to "git commit",
        "get push" to "git push",
        "get pull" to "git pull",
        "a p k" to "APK",
        "a p i" to "API",
        "m c p" to "MCP",
        "u i" to "UI",
        "u x" to "UX",
        "f f m peg" to "ffmpeg",
        "f f mpeg" to "ffmpeg",
        "jarviss" to "Jarvis"
    )

    private val lock = Any()
    private val customRules = LinkedHashMap<String, String>()
    private var lexiconFile: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/voice").apply { mkdirs() }
        lexiconFile = File(dir, "lexicon.json")
        loadLocked()
    }

    fun addRule(heard: String, replacement: String) {
        synchronized(lock) {
            val k = heard.trim().lowercase()
            val v = replacement.trim()
            if (k.isBlank() || v.isBlank()) return
            customRules[k] = v
            persistLocked()
        }
    }

    fun listRules(): Map<String, String> = synchronized(lock) {
        LinkedHashMap<String, String>().apply {
            putAll(defaultRules)
            putAll(customRules)
        }
    }

    /** Applies longest-first case-insensitive phrase corrections with word-boundary safety. */
    fun fix(transcript: String): String {
        if (transcript.isBlank()) return transcript
        val merged = synchronized(lock) {
            LinkedHashMap<String, String>().apply {
                putAll(defaultRules)
                putAll(customRules)
            }
        }
        val sortedKeys = merged.keys.sortedByDescending { it.length }
        var out = transcript
        for (phrase in sortedKeys) {
            val replacement = merged[phrase] ?: continue
            val regex = Regex("""(?i)(?<![A-Za-z0-9])${Regex.escape(phrase)}(?![A-Za-z0-9])""")
            out = regex.replace(out) { replacement }
        }
        return out
    }

    fun clearForTests() = synchronized(lock) {
        customRules.clear()
        lexiconFile = null
    }

    private fun persistLocked() {
        val f = lexiconFile ?: return
        runCatching {
            val json = buildString {
                append('{')
                customRules.entries.forEachIndexed { idx, (k, v) ->
                    if (idx > 0) append(',')
                    append('"').append(k.replace("\\", "\\\\").replace("\"", "\\\"")).append("\":\"")
                    append(v.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
                }
                append('}')
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(f)) { f.writeText(json); tmp.delete() }
        }
    }

    private fun loadLocked() {
        customRules.clear()
        val f = lexiconFile ?: return
        if (!f.isFile) return
        runCatching {
            val o = JSONObject(f.readText())
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                customRules[k.lowercase()] = o.optString(k)
            }
        }
    }
}
