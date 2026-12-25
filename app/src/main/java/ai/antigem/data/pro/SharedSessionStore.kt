package ai.antigem.data.pro

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Unified logical session envelope shared across all 5 coding agents (agy, opencode, claude, codex, dsh).
 * Even though each CLI stores incompatible backend chat formats, this envelope links their chat IDs
 * under one shared session with shared goal, handoff timeline, and git/transcript checkpoint so any
 * agent can resume or jump back into any session without losing context.
 */
object SharedSessionStore {

    data class AgentRunLink(
        val agent: AgentKind,
        val chatId: String,
        val startedAt: Long,
        val reason: String = "start"
    )

    data class SharedSession(
        val id: String,
        val title: String,
        val projectPath: String?,
        val goal: String,
        val createdAt: Long,
        val updatedAt: Long,
        val runs: List<AgentRunLink>,
        val lastCheckpoint: String = ""
    ) {
        val currentRun: AgentRunLink? get() = runs.lastOrNull()
    }

    private val lock = Any()
    private val sessionsMap = LinkedHashMap<String, SharedSession>()
    private val chatToSession = HashMap<String, String>()
    private var storageFile: File? = null

    private val _sessions = MutableStateFlow<List<SharedSession>>(emptyList())
    val sessions: StateFlow<List<SharedSession>> = _sessions.asStateFlow()

    fun init(homeDir: File) {
        synchronized(lock) {
            val dir = File(homeDir, ".agents/sessions").apply { mkdirs() }
            storageFile = File(dir, "sessions.json")
            loadLocked()
        }
    }

    /** Ensure a backend [chatId] belongs to a logical shared session and return that session. */
    fun ensureForChat(
        chatId: String,
        agent: AgentKind,
        title: String = "",
        projectPath: String? = null,
        goal: String = ""
    ): SharedSession = synchronized(lock) {
        val existingId = chatToSession[chatId]
        if (existingId != null) {
            val existing = sessionsMap[existingId]
            if (existing != null) return existing
        }
        val now = System.currentTimeMillis()
        val id = "ss_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val session = SharedSession(
            id = id,
            title = title.ifBlank { "Session (${agent.name.lowercase()})" }.take(64),
            projectPath = projectPath,
            goal = goal.take(4_000),
            createdAt = now,
            updatedAt = now,
            runs = listOf(AgentRunLink(agent = agent, chatId = chatId, startedAt = now, reason = "origin"))
        )
        sessionsMap[id] = session
        chatToSession[chatId] = id
        persistAndEmitLocked()
        session
    }

    /** Link a new backend agent chat (e.g. OpenCode after AGY quota) onto an existing shared session. */
    fun linkHandoff(
        sourceChatId: String,
        sourceAgent: AgentKind,
        targetChatId: String,
        targetAgent: AgentKind,
        title: String,
        projectPath: String?,
        goal: String,
        reason: String,
        checkpoint: String = ""
    ): SharedSession = synchronized(lock) {
        val base = ensureForChat(sourceChatId, sourceAgent, title, projectPath, goal)
        val now = System.currentTimeMillis()
        val updatedRuns = base.runs + AgentRunLink(targetAgent, targetChatId, now, reason)
        val updated = base.copy(
            title = if (title.isNotBlank()) title.take(64) else base.title,
            projectPath = projectPath ?: base.projectPath,
            goal = if (goal.isNotBlank()) goal.take(4_000) else base.goal,
            updatedAt = now,
            runs = updatedRuns,
            lastCheckpoint = checkpoint.take(6_000).ifBlank { base.lastCheckpoint }
        )
        sessionsMap[base.id] = updated
        chatToSession[targetChatId] = base.id
        persistAndEmitLocked()
        updated
    }

    fun findByChat(chatId: String): SharedSession? = synchronized(lock) {
        val id = chatToSession[chatId] ?: return null
        sessionsMap[id]
    }

    fun findById(sessionId: String): SharedSession? = synchronized(lock) {
        sessionsMap[sessionId]
    }

    fun listRecent(limit: Int = 20): List<SharedSession> = synchronized(lock) {
        sessionsMap.values.sortedByDescending { it.updatedAt }.take(limit.coerceIn(1, 100))
    }

    fun clearForTests() = synchronized(lock) {
        sessionsMap.clear()
        chatToSession.clear()
        storageFile = null
        _sessions.value = emptyList()
    }

    private fun persistAndEmitLocked() {
        val sorted = sessionsMap.values.sortedByDescending { it.updatedAt }.take(100)
        _sessions.value = sorted
        val file = storageFile ?: return
        runCatching {
            val arr = JSONArray()
            sorted.forEach { s ->
                val runsArr = JSONArray()
                s.runs.forEach { r ->
                    runsArr.put(
                        JSONObject()
                            .put("agent", r.agent.name)
                            .put("chat_id", r.chatId)
                            .put("started_at", r.startedAt)
                            .put("reason", r.reason)
                    )
                }
                arr.put(
                    JSONObject()
                        .put("id", s.id)
                        .put("title", s.title)
                        .put("project", s.projectPath ?: JSONObject.NULL)
                        .put("goal", s.goal)
                        .put("created_at", s.createdAt)
                        .put("updated_at", s.updatedAt)
                        .put("checkpoint", s.lastCheckpoint)
                        .put("runs", runsArr)
                )
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString())
                tmp.delete()
            }
        }
    }

    private fun loadLocked() {
        sessionsMap.clear()
        chatToSession.clear()
        val file = storageFile ?: return
        if (!file.isFile) {
            _sessions.value = emptyList()
            return
        }
        runCatching {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { continue }
                val runsArr = o.optJSONArray("runs") ?: JSONArray()
                val runs = ArrayList<AgentRunLink>(runsArr.length())
                for (j in 0 until runsArr.length()) {
                    val ro = runsArr.optJSONObject(j) ?: continue
                    val kind = runCatching { AgentKind.valueOf(ro.optString("agent")) }.getOrNull() ?: continue
                    val cid = ro.optString("chat_id").ifBlank { continue }
                    runs.add(AgentRunLink(kind, cid, ro.optLong("started_at"), ro.optString("reason", "start")))
                    chatToSession[cid] = id
                }
                sessionsMap[id] = SharedSession(
                    id = id,
                    title = o.optString("title"),
                    projectPath = if (o.isNull("project")) null else o.optString("project").ifBlank { null },
                    goal = o.optString("goal"),
                    createdAt = o.optLong("created_at"),
                    updatedAt = o.optLong("updated_at"),
                    runs = runs,
                    lastCheckpoint = o.optString("checkpoint")
                )
            }
        }
        _sessions.value = sessionsMap.values.sortedByDescending { it.updatedAt }
    }
}
