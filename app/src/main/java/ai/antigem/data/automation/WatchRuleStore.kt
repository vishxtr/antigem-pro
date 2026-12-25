package ai.antigem.data.automation

import ai.antigem.data.ipc.ProEventBus

/**
 * Persistent zero-LLM-token trigger rules evaluated locally whenever a screen or notification
 * event arrives on [ScreenWatcherState]. When a rule matches, it fires a typed `watch.trigger`
 * event on [ProEventBus] so any waiting agent or workflow wakes immediately.
 */
object WatchRuleStore {

    data class Rule(
        val id: String,
        val matchText: String,
        val packageFilter: String = "",
        val emitTopic: String = "watch.trigger",
        val note: String = "",
        val hits: Int = 0
    )

    private val lock = Any()
    private val rules = LinkedHashMap<String, Rule>()

    fun add(id: String, matchText: String, packageFilter: String = "", emitTopic: String = "watch.trigger", note: String = ""): Rule =
        synchronized(lock) {
            val key = id.trim().lowercase().replace(Regex("""[^a-z0-9_\-]"""), "_").ifBlank { "rule_${System.currentTimeMillis()}" }
            val r = Rule(
                id = key,
                matchText = matchText.trim(),
                packageFilter = packageFilter.trim().lowercase(),
                emitTopic = emitTopic.trim().ifBlank { "watch.trigger" },
                note = note.trim().take(160)
            )
            rules[key] = r
            r
        }

    fun remove(id: String): Boolean = synchronized(lock) {
        rules.remove(id.trim().lowercase()) != null
    }

    fun list(): List<Rule> = synchronized(lock) {
        rules.values.toList()
    }

    /** Evaluates all active rules against an incoming screen event and returns matched rules. */
    fun evaluate(pkg: String, text: String): List<Rule> {
        val lowPkg = pkg.lowercase()
        val lowText = text.lowercase()
        val matched = ArrayList<Rule>()
        synchronized(lock) {
            for ((k, r) in rules) {
                val pkgOk = r.packageFilter.isEmpty() || lowPkg.contains(r.packageFilter)
                val textOk = r.matchText.isEmpty() || lowText.contains(r.matchText.lowercase())
                if (pkgOk && textOk) {
                    val updated = r.copy(hits = r.hits + 1)
                    rules[k] = updated
                    matched.add(updated)
                }
            }
        }
        matched.forEach { r ->
            ProEventBus.publish(r.emitTopic, "rule=${r.id} pkg=$pkg match=${r.matchText} ${r.note}".trim(), "watch")
        }
        return matched
    }

    fun clearForTests() = synchronized(lock) { rules.clear() }
}
