package ai.antigem.data.pro

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Compact per-app navigation memory ("App Skill Cards", inspired by `droidrun/mobile-harness`).
 * Helps Jarvis skip trial-and-error tapping by remembering each app's package, deep links,
 * and verified navigation hints locally.
 */
object AppSkillCardStore {

    data class SkillCard(
        val id: String,
        val packageName: String,
        val title: String,
        val deepLinks: List<String>,
        val tips: String,
        val updatedAtMs: Long
    )

    private val lock = Any()
    private var file: File? = null
    private val cards = LinkedHashMap<String, SkillCard>()

    private val BUILTINS = listOf(
        SkillCard(
            id = "whatsapp",
            packageName = "com.whatsapp",
            title = "WhatsApp",
            deepLinks = listOf("whatsapp://send?text="),
            tips = "Prefer phone_notify_reply for unread messages; else open chat search and type contact name.",
            updatedAtMs = 0L
        ),
        SkillCard(
            id = "youtube",
            packageName = "com.google.android.youtube",
            title = "YouTube",
            deepLinks = listOf("https://www.youtube.com/results?search_query="),
            tips = "Use deep link for instant search instead of tapping the search bar.",
            updatedAtMs = 0L
        ),
        SkillCard(
            id = "chrome",
            packageName = "com.android.chrome",
            title = "Chrome",
            deepLinks = listOf("https://"),
            tips = "Pass full https:// URL to phone_deep_link directly.",
            updatedAtMs = 0L
        ),
        SkillCard(
            id = "dialer",
            packageName = "com.google.android.dialer",
            title = "Phone / Dialer",
            deepLinks = listOf("tel:"),
            tips = "Use tel:<number> deep link for direct dial; ask confirmation before placing calls.",
            updatedAtMs = 0L
        ),
        SkillCard(
            id = "settings",
            packageName = "com.android.settings",
            title = "Android Settings",
            deepLinks = emptyList(),
            tips = "Use phone_shortcut_open (wifi, bluetooth, accounts, sync, hotspot, vpn, battery, dnd, location, privacy) instead of tapping Settings menus.",
            updatedAtMs = 0L
        )
    )

    init {
        resetBuiltinsLocked()
    }

    fun init(homeDir: File) = synchronized(lock) {
        file = File(homeDir, ".agents/app-skill-cards.tsv")
        resetBuiltinsLocked()
        val f = file ?: return@synchronized
        if (!f.isFile) return@synchronized
        runCatching {
            f.forEachLine(Charsets.UTF_8) { line ->
                if (line.isBlank()) return@forEachLine
                val parts = line.split('\t')
                if (parts.size < 6) return@forEachLine
                val id = parts[0].trim().lowercase()
                if (id.isEmpty()) return@forEachLine
                val pkg = parts[1]
                val title = parts[2].ifEmpty { id }
                val links = if (parts[3].isBlank()) emptyList() else parts[3].split('|').filter { it.isNotBlank() }
                val tips = parts[4].replace("\\n", "\n")
                val updatedAt = parts[5].toLongOrNull() ?: 0L
                cards[id] = SkillCard(id, pkg, title, links, tips, updatedAt)
            }
        }
    }

    private fun resetBuiltinsLocked() {
        cards.clear()
        BUILTINS.forEach { cards[it.id] = it }
    }

    fun save(
        id: String,
        packageName: String,
        title: String,
        tips: String,
        deepLinks: List<String> = emptyList()
    ): SkillCard = synchronized(lock) {
        val key = id.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_")
        val card = SkillCard(
            id = key,
            packageName = packageName.trim(),
            title = title.trim().ifEmpty { key },
            deepLinks = deepLinks.filter { it.isNotBlank() },
            tips = tips.trim().take(600),
            updatedAtMs = System.currentTimeMillis()
        )
        cards[key] = card
        persistLocked()
        card
    }

    fun get(idOrPackage: String): SkillCard? = synchronized(lock) {
        val q = idOrPackage.trim().lowercase()
        cards[q] ?: cards.values.firstOrNull {
            it.packageName.equals(q, ignoreCase = true) || it.title.equals(q, ignoreCase = true)
        }
    }

    fun list(): List<SkillCard> = synchronized(lock) { cards.values.toList() }

    private fun persistLocked() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val sb = StringBuilder(1024)
            cards.values.forEach { c ->
                val cleanTips = c.tips.replace('\t', ' ').replace("\r", "").replace("\n", "\\n")
                val cleanLinks = c.deepLinks.joinToString("|") { it.replace('\t', ' ').replace('|', ' ') }
                sb.append(c.id).append('\t')
                    .append(c.packageName.replace('\t', ' ')).append('\t')
                    .append(c.title.replace('\t', ' ')).append('\t')
                    .append(cleanLinks).append('\t')
                    .append(cleanTips).append('\t')
                    .append(c.updatedAtMs).append('\n')
            }
            f.writeText(sb.toString(), Charsets.UTF_8)
        }
    }

    fun clearForTests() = synchronized(lock) {
        file = null
        resetBuiltinsLocked()
    }
}
