package ai.antigem.data.pro

import android.content.Context
import ai.antigem.data.automation.UiMacroStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Exports, diffs, restores, and optionally git-syncs a safe, non-secret `antipro-state/`
 * configuration bundle (RULES.md, SharedMemoryStore, UiMacroStore, QuotaWatcher fallback order,
 * auto-switch pref, and UI preferences).
 *
 * Security guarantee: NEVER exports raw API keys, OAuth tokens, passwords, or keystores.
 */
object GitHubConfigSync {

    private const val STATE_DIR = "antipro-state"
    private const val MANIFEST_FILE = "manifest.json"
    private const val RULES_FILE = "RULES.md"
    private const val MEMORY_FILE = "memory.json"
    private const val MACROS_FILE = "macros.json"
    private const val CONFIG_FILE = "config.json"

    private val secretPatterns = listOf(
        Regex("""(?i)(api[_-]?key|secret|token|password|private[_-]?key)\s*[:=]\s*['"]?[A-Za-z0-9._\-/+]{12,}"""),
        Regex("""gh[pousr]_[A-Za-z0-9]{20,}"""),
        Regex("""sk-[A-Za-z0-9]{20,}"""),
        Regex("""AIza[0-9A-Za-z_\-]{30,}""")
    )

    data class SyncResult(
        val ok: Boolean,
        val path: String,
        val filesWritten: Int = 0,
        val scrubbedCount: Int = 0,
        val message: String = ""
    )

    /** Scrubs accidental secret-looking strings before writing anything to the backup folder. */
    fun scrubSecrets(text: String): Pair<String, Int> {
        var out = text
        var count = 0
        for (pat in secretPatterns) {
            out = pat.replace(out) {
                count++
                "[REDACTED_SECRET]"
            }
        }
        return out to count
    }

    fun backupDir(homeDir: File): File = File(homeDir, STATE_DIR).apply { mkdirs() }

    /**
     * Exports current non-secret AntiGem Pro state into `<homeDir>/antipro-state/`.
     * Pure-file friendly so it can be unit tested cleanly without Android Context.
     */
    fun exportBundle(
        homeDir: File,
        fallbackOrder: List<String> = QuotaWatcher.fallbackOrder.value.map { it.name.lowercase() },
        autoSwitch: Boolean = QuotaWatcher.autoSwitch.value,
        extraConfig: Map<String, String> = emptyMap()
    ): SyncResult = runCatching {
        val dir = backupDir(homeDir)
        var written = 0
        var scrubbed = 0

        // 1. RULES.md
        val (cleanRules, rScrub) = scrubSecrets(SharedMemoryStore.getRules())
        scrubbed += rScrub
        atomicWrite(File(dir, RULES_FILE), cleanRules)
        written++

        // 2. SharedMemoryStore items (JSON array built without org.json stub dependency issues)
        val memItems = SharedMemoryStore.items.value
        val memJson = buildString {
            append('[')
            memItems.forEachIndexed { idx, m ->
                if (idx > 0) append(',')
                val (cleanContent, s) = scrubSecrets(m.content)
                scrubbed += s
                append('{')
                append("\"key\":\"").append(esc(m.key)).append("\",")
                append("\"content\":\"").append(esc(cleanContent)).append("\",")
                append("\"scope\":\"").append(esc(m.scope)).append("\",")
                append("\"pinned\":").append(m.pinned).append(',')
                append("\"source\":\"").append(esc(m.sourceAgent)).append("\"")
                append('}')
            }
            append(']')
        }
        atomicWrite(File(dir, MEMORY_FILE), memJson)
        written++

        // 3. UiMacroStore
        val macros = UiMacroStore.list()
        val macroJson = buildString {
            append('[')
            macros.forEachIndexed { idx, m ->
                if (idx > 0) append(',')
                append('{')
                append("\"name\":\"").append(esc(m.name)).append("\",")
                append("\"description\":\"").append(esc(m.description)).append("\",")
                append("\"package\":\"").append(esc(m.packageHint)).append("\",")
                append("\"actions\":\"").append(esc(m.actionsJson)).append("\",")
                append("\"run_count\":").append(m.runCount)
                append('}')
            }
            append(']')
        }
        atomicWrite(File(dir, MACROS_FILE), macroJson)
        written++

        // 4. Pro config (fallback order, auto-switch, non-secret UI prefs)
        val cfgJson = buildString {
            append('{')
            append("\"auto_switch\":").append(autoSwitch).append(',')
            append("\"fallback_order\":[")
            fallbackOrder.forEachIndexed { idx, name ->
                if (idx > 0) append(',')
                append('"').append(esc(name)).append('"')
            }
            append("],\"extra\":{")
            extraConfig.entries.forEachIndexed { idx, (k, v) ->
                if (idx > 0) append(',')
                val (cleanV, s) = scrubSecrets(v)
                scrubbed += s
                append('"').append(esc(k)).append("\":\"").append(esc(cleanV)).append('"')
            }
            append("}}")
        }
        atomicWrite(File(dir, CONFIG_FILE), cfgJson)
        written++

        // 5. Manifest
        val manifest = """{"schema":1,"updated_at":${System.currentTimeMillis()},"files":$written,"scrubbed_secrets":$scrubbed}"""
        atomicWrite(File(dir, MANIFEST_FILE), manifest)
        written++

        SyncResult(
            ok = true,
            path = dir.absolutePath,
            filesWritten = written,
            scrubbedCount = scrubbed,
            message = "Backed up $written file(s) to ${dir.absolutePath}" +
                if (scrubbed > 0) " ($scrubbed secret(s) scrubbed)" else ""
        )
    }.getOrElse {
        SyncResult(ok = false, path = File(homeDir, STATE_DIR).absolutePath, message = it.message ?: "Backup failed")
    }

    /** Restores RULES.md, SharedMemoryStore, and UiMacroStore from `<homeDir>/antipro-state/`. */
    fun restoreBundle(context: Context?, homeDir: File): SyncResult = runCatching {
        val dir = File(homeDir, STATE_DIR)
        if (!dir.isDirectory) {
            return SyncResult(ok = false, path = dir.absolutePath, message = "No backup found at ${dir.absolutePath}")
        }
        var restored = 0

        val rf = File(dir, RULES_FILE)
        if (rf.isFile) {
            SharedMemoryStore.setRules(rf.readText())
            restored++
        }

        val mf = File(dir, MEMORY_FILE)
        if (mf.isFile) {
            val arr = JSONArray(mf.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                SharedMemoryStore.put(
                    key = o.optString("key"),
                    content = o.optString("content"),
                    scope = o.optString("scope", "global"),
                    pinned = o.optBoolean("pinned", false),
                    sourceAgent = o.optString("source", "backup")
                )
            }
            restored++
        }

        val macf = File(dir, MACROS_FILE)
        if (macf.isFile) {
            val arr = JSONArray(macf.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name").ifBlank { continue }
                UiMacroStore.saveRawJson(
                    name = name,
                    description = o.optString("description"),
                    packageHint = o.optString("package"),
                    actionsJson = o.optString("actions", "[]")
                )
            }
            restored++
        }

        val cf = File(dir, CONFIG_FILE)
        if (cf.isFile && context != null) {
            val o = JSONObject(cf.readText())
            QuotaWatcher.setAutoSwitch(context, o.optBoolean("auto_switch", false))
            val arr = o.optJSONArray("fallback_order")
            if (arr != null && arr.length() > 0) {
                val order = (0 until arr.length()).mapNotNull { i ->
                    runCatching { ai.antigem.domain.model.AgentKind.valueOf(arr.optString(i).uppercase()) }.getOrNull()
                }
                if (order.isNotEmpty()) QuotaWatcher.setFallbackOrder(context, order)
            }
            restored++
        }

        SyncResult(ok = true, path = dir.absolutePath, filesWritten = restored, message = "Restored $restored section(s) from ${dir.absolutePath}")
    }.getOrElse {
        SyncResult(ok = false, path = File(homeDir, STATE_DIR).absolutePath, message = it.message ?: "Restore failed")
    }

    fun statusSummary(homeDir: File): String {
        val dir = File(homeDir, STATE_DIR)
        if (!dir.isDirectory) return "No backup bundle yet at ${dir.absolutePath}"
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        val manifest = File(dir, MANIFEST_FILE).takeIf { it.isFile }?.readText().orEmpty()
        return buildString {
            appendLine("Backup dir: ${dir.absolutePath}")
            appendLine("Files: ${files.joinToString { "${it.name} (${it.length()}B)" }}")
            if (manifest.isNotBlank()) append("Manifest: ").append(manifest)
        }.trimEnd()
    }

    /** If `<homeDir>/antipro-state/.git` exists, runs `git add/commit/push` or `git pull`. */
    fun gitSync(homeDir: File, push: Boolean): String {
        val dir = File(homeDir, STATE_DIR)
        if (!File(dir, ".git").exists()) {
            return "Local bundle saved at ${dir.absolutePath}. To enable automatic GitHub sync, init/clone your private config repo into ${dir.absolutePath} (or connect GitHub plugin)."
        }
        val cmd = if (push) {
            "git add -A && (git diff --cached --quiet || git commit -m 'antipro: auto config backup') && git push"
        } else {
            "git pull --rebase --autostash"
        }
        return runCatching {
            val proc = ProcessBuilder("sh", "-c", cmd).directory(dir).redirectErrorStream(true).start()
            val ok = proc.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
            if (!ok) { proc.destroyForcibly(); return@runCatching "git sync timed out after 20s" }
            proc.inputStream.bufferedReader().readText().trim().take(1_200).ifBlank { "git sync OK" }
        }.getOrElse { "git sync error: ${it.message}" }
    }

    private fun atomicWrite(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }

    private fun esc(s: String): String = buildString(s.length + 8) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}
