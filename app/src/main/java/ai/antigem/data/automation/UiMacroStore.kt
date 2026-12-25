package ai.antigem.data.automation

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Reusable Android UI macro cache (`~/.agents/macros/macros.json`) inspired by AutoDroid / MobA.
 * Stores verified multi-step `android_batch` action sequences so repeated workflows run in
 * ONE tool call with zero extra reasoning turns.
 */
object UiMacroStore {

    data class Macro(
        val name: String,
        val description: String,
        val packageHint: String,
        val actionsJson: String,
        val runCount: Int = 0
    )

    private val lock = Any()
    private val map = LinkedHashMap<String, Macro>()
    private var file: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/macros").apply { mkdirs() }
        file = File(dir, "macros.json")
        loadLocked()
    }

    fun save(name: String, description: String, packageHint: String, actions: JSONArray): Macro =
        saveRawJson(name, description, packageHint, actions.toString())

    fun saveRawJson(name: String, description: String, packageHint: String, actionsJson: String): Macro = synchronized(lock) {
        val key = name.trim().lowercase().replace(Regex("""[^a-z0-9_\-]"""), "_")
        require(key.isNotBlank()) { "macro name is required" }
        val macro = Macro(
            name = key,
            description = description.trim().take(200),
            packageHint = packageHint.trim().take(120),
            actionsJson = actionsJson,
            runCount = map[key]?.runCount ?: 0
        )
        map[key] = macro
        persistLocked()
        macro
    }

    fun get(name: String): Macro? = synchronized(lock) {
        map[name.trim().lowercase()]
    }

    fun recordRun(name: String) {
        synchronized(lock) {
            val key = name.trim().lowercase()
            val m = map[key] ?: return
            map[key] = m.copy(runCount = m.runCount + 1)
            persistLocked()
        }
    }

    fun list(): List<Macro> = synchronized(lock) {
        map.values.sortedByDescending { it.runCount }
    }

    fun delete(name: String): Boolean = synchronized(lock) {
        val removed = map.remove(name.trim().lowercase()) != null
        if (removed) persistLocked()
        removed
    }

    fun clearForTests() = synchronized(lock) {
        map.clear()
        file = null
    }

    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            val arr = JSONArray()
            map.values.forEach { m ->
                arr.put(
                    JSONObject()
                        .put("name", m.name)
                        .put("description", m.description)
                        .put("package", m.packageHint)
                        .put("actions", m.actionsJson)
                        .put("run_count", m.runCount)
                )
            }
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(target)) { target.writeText(arr.toString()); tmp.delete() }
        }
    }

    private fun loadLocked() {
        map.clear()
        val target = file ?: return
        if (!target.isFile) return
        runCatching {
            val arr = JSONArray(target.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val n = o.optString("name").ifBlank { continue }
                map[n] = Macro(
                    name = n,
                    description = o.optString("description"),
                    packageHint = o.optString("package"),
                    actionsJson = o.optString("actions", "[]"),
                    runCount = o.optInt("run_count", 0)
                )
            }
        }
    }
}
