package ai.antigem.data.pro

import java.io.File
import java.util.UUID

/**
 * Offline-first, git-native task DAG inspired by `gastownhall/beads` / `beads_rust`.
 *
 * Persisted as pure-Kotlin JSONL at `<root>/.beads/issues.jsonl` (zero `org.json` stub issues).
 * Supports parent epics, blocker edges (`blockedBy`), discovered-from links, and O(n) `ready()`
 * queries returning only open tasks whose blockers are all `done`.
 */
object TaskDagStore {

    enum class Status(val id: String) {
        OPEN("open"),
        IN_PROGRESS("in_progress"),
        DONE("done");

        companion object {
            fun fromId(raw: String?): Status =
                entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: OPEN
        }
    }

    data class TaskNode(
        val id: String,
        val title: String,
        val body: String = "",
        val status: Status = Status.OPEN,
        val parentId: String? = null,
        val blockedBy: List<String> = emptyList(),
        val discoveredFromId: String? = null,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private val lock = Any()
    private val tasks = LinkedHashMap<String, TaskNode>()
    private var jsonlFile: File? = null

    fun init(projectRoot: File) = synchronized(lock) {
        val dir = File(projectRoot, ".beads").apply { mkdirs() }
        jsonlFile = File(dir, "issues.jsonl")
        loadLocked()
    }

    fun create(
        title: String,
        body: String = "",
        parentId: String? = null,
        blockedBy: List<String> = emptyList(),
        discoveredFromId: String? = null
    ): TaskNode = synchronized(lock) {
        val cleanTitle = title.trim().take(180)
        require(cleanTitle.isNotEmpty()) { "task title must not be blank" }
        val id = "bd-" + UUID.randomUUID().toString().replace("-", "").take(6)
        val node = TaskNode(
            id = id,
            title = cleanTitle,
            body = body.trim().take(1_200),
            status = Status.OPEN,
            parentId = parentId?.trim()?.takeIf { it.isNotEmpty() },
            blockedBy = blockedBy.map { it.trim() }.filter { it.isNotEmpty() && it != id }.distinct(),
            discoveredFromId = discoveredFromId?.trim()?.takeIf { it.isNotEmpty() },
            updatedAtMs = System.currentTimeMillis()
        )
        tasks[id] = node
        persistLocked()
        node
    }

    fun setStatus(id: String, status: Status): TaskNode? = synchronized(lock) {
        val cur = tasks[id] ?: return@synchronized null
        val next = cur.copy(status = status, updatedAtMs = System.currentTimeMillis())
        tasks[id] = next
        persistLocked()
        next
    }

    fun addBlocker(taskId: String, blockerId: String): Boolean = synchronized(lock) {
        if (taskId == blockerId) return@synchronized false
        val cur = tasks[taskId] ?: return@synchronized false
        if (!tasks.containsKey(blockerId)) return@synchronized false
        if (blockerId in cur.blockedBy) return@synchronized true
        tasks[taskId] = cur.copy(blockedBy = cur.blockedBy + blockerId, updatedAtMs = System.currentTimeMillis())
        persistLocked()
        true
    }

    /** Returns only OPEN tasks whose declared blockers are ALL `DONE` (or absent). */
    fun ready(): List<TaskNode> = synchronized(lock) {
        tasks.values.filter { node ->
            node.status == Status.OPEN && node.blockedBy.all { bid ->
                val blocker = tasks[bid]
                blocker == null || blocker.status == Status.DONE
            }
        }.sortedBy { it.updatedAtMs }
    }

    fun listAll(): List<TaskNode> = synchronized(lock) {
        tasks.values.sortedBy { it.updatedAtMs }
    }

    fun treeSummary(): String = synchronized(lock) {
        if (tasks.isEmpty()) return "No tasks."
        val byParent = tasks.values.groupBy { it.parentId }
        val sb = StringBuilder()
        fun render(node: TaskNode, depth: Int) {
            repeat(depth) { sb.append("  ") }
            val blockTag = if (node.status == Status.OPEN && node.blockedBy.any { tasks[it]?.status != Status.DONE }) {
                " [BLOCKED:${node.blockedBy.joinToString(",")}]"
            } else ""
            sb.append("- ").append(node.id).append(" [").append(node.status.id).append("] ")
                .append(node.title).append(blockTag).append('\n')
            byParent[node.id].orEmpty().forEach { child -> render(child, depth + 1) }
        }
        val roots = tasks.values.filter { it.parentId == null || !tasks.containsKey(it.parentId) }
        roots.forEach { render(it, 0) }
        sb.toString().trimEnd()
    }

    fun clearForTests() = synchronized(lock) {
        tasks.clear()
        jsonlFile = null
    }

    private fun esc(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun unesc(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    '"' -> append('"')
                    '\\' -> append('\\')
                    else -> append(n)
                }
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }

    private fun extractStr(json: String, key: String): String? {
        val m = Regex(""""$key"\s*:\s*"((?:\\.|[^"\\])*)"""").find(json) ?: return null
        return unesc(m.groupValues[1])
    }

    private fun extractLong(json: String, key: String): Long? {
        val m = Regex(""""$key"\s*:\s*(\d+)""").find(json) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    private fun extractList(json: String, key: String): List<String> {
        val m = Regex(""""$key"\s*:\s*\[([^\]]*)]""").find(json) ?: return emptyList()
        return Regex(""""((?:\\.|[^"\\])*)"""").findAll(m.groupValues[1])
            .map { unesc(it.groupValues[1]) }
            .filter { it.isNotEmpty() }
            .toList()
    }

    private fun toJsonLine(n: TaskNode): String = buildString(180) {
        append("""{"id":"""").append(esc(n.id)).append("""","title":"""").append(esc(n.title))
            .append("""","body":"""").append(esc(n.body))
            .append("""","status":"""").append(n.status.id).append('"')
        if (n.parentId != null) append(""","parent_id":"""").append(esc(n.parentId)).append('"')
        if (n.discoveredFromId != null) append(""","discovered_from":"""").append(esc(n.discoveredFromId)).append('"')
        append(""","blocked_by":[""").append(n.blockedBy.joinToString(",") { "\"${esc(it)}\"" }).append(']')
        append(""","updated_at":""" + n.updatedAtMs + "}")
    }

    private fun loadLocked() {
        tasks.clear()
        val f = jsonlFile ?: return
        if (!f.isFile) return
        runCatching {
            f.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trim()
                if (!trimmed.startsWith("{")) return@forEachLine
                val id = extractStr(trimmed, "id") ?: return@forEachLine
                val title = extractStr(trimmed, "title") ?: return@forEachLine
                val body = extractStr(trimmed, "body").orEmpty()
                val status = Status.fromId(extractStr(trimmed, "status"))
                val parentId = extractStr(trimmed, "parent_id")
                val discovered = extractStr(trimmed, "discovered_from")
                val blockedBy = extractList(trimmed, "blocked_by")
                val updated = extractLong(trimmed, "updated_at") ?: 0L
                tasks[id] = TaskNode(id, title, body, status, parentId, blockedBy, discovered, updated)
            }
        }
    }

    private fun persistLocked() {
        val f = jsonlFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val text = tasks.values.joinToString("\n") { toJsonLine(it) } + if (tasks.isEmpty()) "" else "\n"
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            tmp.renameTo(f)
        }
    }
}
