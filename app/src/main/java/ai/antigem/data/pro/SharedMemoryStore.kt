package ai.antigem.data.pro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Local-first shared memory store (`~/.agents/memory/memory.json`) and unified rulebook
 * (`~/.agents/RULES.md`) accessible to all 5 coding agents. Keeps pinned facts, decisions,
 * constraints, and bug notes compact and searchable to minimize prompt tokens.
 */
object SharedMemoryStore {

    data class MemoryItem(
        val id: String,
        val key: String,
        val content: String,
        val scope: String = "global", // "global" or session/project tag
        val pinned: Boolean = false,
        val sourceAgent: String = "user",
        val updatedAt: Long = System.currentTimeMillis()
    )

    private const val MAX_ITEMS = 250
    private val lock = Any()
    private val itemsList = ArrayList<MemoryItem>()
    private var memoryFile: File? = null
    private var rulesFile: File? = null

    private val _items = MutableStateFlow<List<MemoryItem>>(emptyList())
    val items: StateFlow<List<MemoryItem>> = _items.asStateFlow()

    private val _rules = MutableStateFlow("")
    val rules: StateFlow<String> = _rules.asStateFlow()

    fun init(homeDir: File) {
        synchronized(lock) {
            val agentsDir = File(homeDir, ".agents").apply { mkdirs() }
            val memDir = File(agentsDir, "memory").apply { mkdirs() }
            memoryFile = File(memDir, "memory.json")
            rulesFile = File(agentsDir, "RULES.md")
            loadLocked()
        }
    }

    fun put(
        key: String,
        content: String,
        scope: String = "global",
        pinned: Boolean = false,
        sourceAgent: String = "agent"
    ): MemoryItem = synchronized(lock) {
        val cleanKey = key.trim().ifBlank { "note_${System.currentTimeMillis()}" }.take(80)
        val cleanContent = content.trim().take(2_000)
        val existingIdx = itemsList.indexOfFirst { it.key.equals(cleanKey, ignoreCase = true) && it.scope == scope }
        val item = MemoryItem(
            id = if (existingIdx >= 0) itemsList[existingIdx].id else "mem_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            key = cleanKey,
            content = cleanContent,
            scope = scope.trim().ifBlank { "global" },
            pinned = pinned || (existingIdx >= 0 && itemsList[existingIdx].pinned),
            sourceAgent = sourceAgent,
            updatedAt = System.currentTimeMillis()
        )
        if (existingIdx >= 0) itemsList[existingIdx] = item else itemsList.add(item)
        trimLocked()
        persistLocked()
        item
    }

    fun togglePin(id: String): Boolean = synchronized(lock) {
        val idx = itemsList.indexOfFirst { it.id == id }
        if (idx < 0) return false
        itemsList[idx] = itemsList[idx].copy(pinned = !itemsList[idx].pinned, updatedAt = System.currentTimeMillis())
        persistLocked()
        true
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val removed = itemsList.removeAll { it.id == id }
        if (removed) persistLocked()
        removed
    }

    fun search(query: String, scope: String? = null, limit: Int = 12): List<MemoryItem> = synchronized(lock) {
        val q = query.trim().lowercase()
        val tokens = q.split(Regex("""\s+""")).filter { it.isNotBlank() }
        val pool = itemsList.filter { scope.isNullOrBlank() || it.scope == "global" || it.scope == scope }
        if (tokens.isEmpty()) {
            return pool.sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt }).take(limit)
        }
        if (AntiproRustCore.loaded && pool.size > 1) {
            val tsv = buildString(pool.size * 96) {
                for (item in pool) {
                    val hay = "${item.key} ${item.content} ${item.scope}"
                        .replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
                    append(item.id).append('\t').append(hay).append('\n')
                }
            }
            val rustBatch = AntiproRustCore.batchScoreMemoryOrNull(query, tsv, pool.size)
            if (rustBatch != null) {
                if (rustBatch.isBlank()) return emptyList()
                val byId = pool.associateBy { it.id }
                return rustBatch.lineSequence()
                    .mapNotNull { line ->
                        val tab = line.indexOf('\t')
                        if (tab <= 0) return@mapNotNull null
                        val id = line.substring(0, tab)
                        val score = line.substring(tab + 1).toIntOrNull() ?: return@mapNotNull null
                        val item = byId[id] ?: return@mapNotNull null
                        item to (score + if (item.pinned) 2 else 0)
                    }
                    .sortedWith(compareByDescending<Pair<MemoryItem, Int>> { it.second }.thenByDescending { it.first.updatedAt })
                    .take(limit)
                    .map { it.first }
                    .toList()
            }
        }
        return pool.mapNotNull { item ->
            val hay = "${item.key} ${item.content} ${item.scope}"
            val rustScore = AntiproRustCore.memoryScoreOrNull(query, hay)
            val score = rustScore ?: (tokens.count { hay.lowercase().contains(it) } * 4)
            if (score > 0) item to (score + if (item.pinned) 2 else 0) else null
        }.sortedWith(compareByDescending<Pair<MemoryItem, Int>> { it.second }.thenByDescending { it.first.updatedAt })
            .take(limit)
            .map { it.first }
    }

    /** Compact Markdown snippet injected into handoff prompts so tokens stay minimal. */
    fun buildContextSnippet(scope: String? = null, maxChars: Int = 1_800): String = synchronized(lock) {
        val rulesText = _rules.value.trim()
        val selected = itemsList
            .filter { scope.isNullOrBlank() || it.scope == "global" || it.scope == scope }
            .sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt })
            .take(15)
        buildString {
            if (rulesText.isNotBlank()) {
                appendLine("### Shared User Rules")
                appendLine(rulesText.take(maxChars / 2))
            }
            if (selected.isNotEmpty()) {
                if (isNotEmpty()) appendLine()
                appendLine("### Shared Memory")
                for (m in selected) {
                    val line = "- ${if (m.pinned) "[PIN] " else ""}${m.key}: ${m.content.replace('\n', ' ').take(220)}"
                    if (length + line.length + 1 > maxChars) break
                    appendLine(line)
                }
            }
        }.trim()
    }

    /**
     * Token-efficient top-K retrieval snippet: always includes user rules + pinned facts,
     * then fills remaining budget ONLY with memories relevant to [query] instead of linearly
     * dumping the entire store into every prompt.
     */
    fun buildRelevantContextSnippet(
        query: String,
        scope: String? = null,
        maxChars: Int = 1_200,
        topK: Int = 5
    ): String {
        val rulesText = getRules().trim()
        val relevant = if (query.isBlank()) {
            search("", scope = scope, limit = topK)
        } else {
            val hits = search(query, scope = scope, limit = topK)
            val pinned = synchronized(lock) {
                itemsList.filter { it.pinned && (scope.isNullOrBlank() || it.scope == "global" || it.scope == scope) }
            }
            (pinned + hits).distinctBy { it.id }.take(topK)
        }
        return buildString {
            if (rulesText.isNotBlank()) {
                appendLine("### Shared User Rules")
                appendLine(rulesText.take(maxChars / 2))
            }
            if (relevant.isNotEmpty()) {
                if (isNotEmpty()) appendLine()
                appendLine("### Relevant Memory (top-${relevant.size})")
                for (m in relevant) {
                    val line = "- ${if (m.pinned) "[PIN] " else ""}${m.key}: ${m.content.replace('\n', ' ').take(200)}"
                    if (length + line.length + 1 > maxChars) break
                    appendLine(line)
                }
            }
        }.trim()
    }

    fun getRules(): String = synchronized(lock) { _rules.value }

    fun setRules(text: String) = synchronized(lock) {
        val clean = text.trim().take(8_000)
        _rules.value = clean
        rulesFile?.let { f ->
            runCatching {
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, "${f.name}.tmp")
                tmp.writeText(clean)
                if (!tmp.renameTo(f)) { f.writeText(clean); tmp.delete() }
            }
        }
    }

    fun clearForTests() = synchronized(lock) {
        itemsList.clear()
        memoryFile = null
        rulesFile = null
        _items.value = emptyList()
        _rules.value = ""
    }

    private fun trimLocked() {
        if (itemsList.size <= MAX_ITEMS) return
        val pinned = itemsList.filter { it.pinned }
        val unpinned = itemsList.filter { !it.pinned }.sortedByDescending { it.updatedAt }
        itemsList.clear()
        itemsList.addAll(pinned)
        itemsList.addAll(unpinned.take((MAX_ITEMS - pinned.size).coerceAtLeast(0)))
    }

    private fun persistLocked() {
        val snapshot = itemsList.sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt })
        _items.value = snapshot
        val file = memoryFile ?: return
        runCatching {
            val arr = JSONArray()
            snapshot.forEach { m ->
                arr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("key", m.key)
                        .put("content", m.content)
                        .put("scope", m.scope)
                        .put("pinned", m.pinned)
                        .put("source", m.sourceAgent)
                        .put("updated_at", m.updatedAt)
                )
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) { file.writeText(arr.toString()); tmp.delete() }
        }
    }

    private fun loadLocked() {
        itemsList.clear()
        val rf = rulesFile
        _rules.value = if (rf != null && rf.isFile) runCatching { rf.readText() }.getOrDefault("") else ""
        val mf = memoryFile ?: return
        if (!mf.isFile) { _items.value = emptyList(); return }
        runCatching {
            val arr = JSONArray(mf.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                itemsList.add(
                    MemoryItem(
                        id = o.optString("id"),
                        key = o.optString("key"),
                        content = o.optString("content"),
                        scope = o.optString("scope", "global"),
                        pinned = o.optBoolean("pinned", false),
                        sourceAgent = o.optString("source", "user"),
                        updatedAt = o.optLong("updated_at")
                    )
                )
            }
        }
        _items.value = itemsList.sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt })
    }
}
