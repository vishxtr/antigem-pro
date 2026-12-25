package ai.antigem.data.teams

import ai.antigem.data.teams.chats.ChatEngine
import ai.antigem.data.teams.safety.TeamNeeds
import ai.antigem.data.teams.tasks.TaskEngine
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.launch

/**
 * Full Teams control surface for Jarvis and AI agents (members, teams, roster, group chats, tasks, pause/resume,
 * Needs-you items).
 */
object JarvisTeams {
    private val c get() = TeamCore

    private fun parseAgent(raw: String): AgentKind = when (raw.trim().lowercase()) {
        "claude", "claude_code", "claudecode" -> AgentKind.CLAUDE
        "agy", "antigravity" -> AgentKind.AGY
        "opencode", "open_code" -> AgentKind.OPENCODE
        "codex", "openai" -> AgentKind.CODEX
        "dsh", "deepseek", "deepseek_harness" -> AgentKind.DSH
        else -> runCatching { AgentKind.valueOf(raw.trim().uppercase()) }.getOrNull()
            ?: error("Unknown agent \"$raw\". Use claude, agy, opencode, codex or dsh.")
    }

    private fun parseAccess(raw: String): String {
        val v = raw.trim().lowercase().ifEmpty { Access.EDIT }
        require(v in Access.ORDER) { "Unknown access \"$raw\". Use: ${Access.ORDER.joinToString()}." }
        return v
    }

    private fun findTeam(nameOrId: String): Team? {
        val key = nameOrId.trim().removePrefix("@")
        return c.teams.value.firstOrNull { it.id == key }
            ?: c.teams.value.firstOrNull { it.name.equals(key, true) }
            ?: c.teams.value.firstOrNull { it.name.replace(" ", "").equals(key.replace(" ", ""), true) }
    }

    private fun findMember(nameOrId: String): Member? {
        val key = nameOrId.trim().removePrefix("@")
        return c.member(key)
    }

    private fun findTask(numOrId: String): TeamTask? {
        val key = numOrId.trim().removePrefix("#")
        val num = key.toIntOrNull()
        return if (num != null) c.db.tasks().firstOrNull { it.num == num }
        else c.db.tasks().firstOrNull { it.id == key }
    }

    fun overview(): String {
        if (!c.attached) return "Teams is not ready yet (open the app first)."
        val members = c.members.value
        if (members.isEmpty()) return "Teams has no members yet. Create some with jarvis_teams_create_member or in Teams → New."
        return buildString {
            if (c.company.value.paused) appendLine("Global state: PAUSED")
            appendLine("Members:")
            members.forEach { m ->
                val pauseFlag = if (m.paused) " [paused]" else ""
                val modelInfo = m.talk.model.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                appendLine("- ${m.name} [id=${m.id}]${if (m.role.isNotBlank()) " · ${m.role}" else ""} · ${ai.antigem.data.teams.health.MemberHealth.agentName(m.agentKind)}$modelInfo · access=${m.access}$pauseFlag · ${c.stateLine(m.id)}")
            }
            c.teams.value.takeIf { it.isNotEmpty() }?.let { ts ->
                appendLine("Teams:")
                ts.forEach { t ->
                    val pauseFlag = if (t.paused) " [paused]" else ""
                    appendLine("- ${t.name} [id=${t.id}]$pauseFlag (lead ${c.member(t.lead)?.name ?: "none"}): ${t.members.mapNotNull { c.member(it)?.name }.joinToString()}")
                }
            }
            val open = c.db.tasks().filter { !it.settled }
            appendLine(if (open.isEmpty()) "Open tasks: none." else "Open tasks:")
            open.take(15).forEach { appendLine("- #${it.num} [id=${it.id}] ${it.title} · ${TaskEngine.nameOf(it.owner)} · ${TaskEngine.statusWord(it.status)}") }
            val needs = TeamNeeds.items.value
            appendLine(if (needs.isEmpty()) "Needs you: nothing." else "Needs you (answer with jarvis_teams_answer id=…):")
            needs.forEach { n -> appendLine("- id=${n.id} · ${n.kind} · ${c.member(n.memberId)?.name ?: "Teams"}: ${n.text.take(200).replace('\n', ' ')} (${n.why})") }
        }.trim()
    }

    /** Create a new Teams member with optional model, effort, access level, project folder, and SOUL.md instructions. */
    fun createMember(
        name: String,
        agent: String,
        role: String = "",
        about: String = "",
        model: String = "",
        effort: String = "",
        workModel: String = "",
        workEffort: String = "",
        soul: String = "",
        access: String = Access.EDIT,
        folder: String? = null
    ): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val kind = parseAgent(agent)
        val lvl = parseAccess(access)
        val m = c.createMember(
            TeamCore.NewMember(
                name = name,
                agent = kind,
                role = role,
                about = about,
                model = model,
                effort = effort,
                workModel = workModel,
                workEffort = workEffort,
                soul = soul,
                access = lvl,
                folder = folder?.takeIf { it.isNotBlank() }
            )
        ).getOrThrow()
        "Created member ${m.name} (id=${m.id}, agent=${m.agent}, role=${m.role.ifBlank { "none" }}, access=${m.access})."
    }

    /** Update an existing Teams member. Only non-null fields are changed. */
    fun updateMember(
        nameOrId: String,
        newName: String? = null,
        agent: String? = null,
        role: String? = null,
        about: String? = null,
        model: String? = null,
        effort: String? = null,
        access: String? = null,
        folder: String? = null,
        paused: Boolean? = null,
        soul: String? = null
    ): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val cur = findMember(nameOrId) ?: error("No member called \"$nameOrId\".")
        val nextName = newName?.takeIf { it.isNotBlank() }?.let { c.cleanName(it).ifEmpty { error("Invalid name") } } ?: cur.name
        val nextAgent = agent?.takeIf { it.isNotBlank() }?.let { parseAgent(it).name } ?: cur.agent
        val nextAccess = access?.takeIf { it.isNotBlank() }?.let(::parseAccess) ?: cur.access
        val nextCeiling = if (Access.rank(nextAccess) > Access.rank(cur.accessCeiling)) nextAccess else cur.accessCeiling
        val nextTalk = ModelChoice(
            model = model?.trim() ?: cur.talk.model,
            effort = effort?.trim() ?: cur.talk.effort
        )
        val updated = cur.copy(
            name = nextName,
            agent = nextAgent,
            role = role?.trim() ?: cur.role,
            about = about?.trim() ?: cur.about,
            talk = nextTalk,
            access = nextAccess,
            accessCeiling = nextCeiling,
            folder = if (folder != null) folder.trim().ifBlank { null } else cur.folder,
            paused = paused ?: cur.paused
        )
        c.updateMember(updated).getOrThrow()
        if (soul != null) c.files.writeMemberFile(cur.id, "SOUL.md", soul.trim() + "\n")
        "Updated member ${updated.name} (id=${updated.id}, agent=${updated.agent}, access=${updated.access}, paused=${updated.paused})."
    }

    /** Delete a Teams member by name or id. */
    suspend fun deleteMember(nameOrId: String): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val cur = findMember(nameOrId) ?: error("No member called \"$nameOrId\".")
        c.deleteMember(cur.id)
        "Deleted member ${cur.name}."
    }

    /** Create a real team in Teams (auto-creates its team chat and sets member home teams). */
    fun createTeam(name: String, purpose: String = "", lead: String? = null, memberNames: List<String> = emptyList()): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val leadId = lead?.takeIf { it.isNotBlank() }?.let { findMember(it)?.id ?: error("Lead member \"$it\" not found.") }
        val ids = memberNames.map { raw -> findMember(raw)?.id ?: error("Member \"$raw\" not found.") }
        val t = c.createTeam(name, purpose, leadId, ids).getOrThrow()
        "Created team \"${t.name}\" (id=${t.id}, lead=${c.member(t.lead)?.name ?: "none"}, members=${t.members.mapNotNull { c.member(it)?.name }.joinToString()})."
    }

    /** Update an existing team's name, purpose, lead, folder, reach, or paused state. */
    fun updateTeam(
        nameOrId: String,
        newName: String? = null,
        purpose: String? = null,
        lead: String? = null,
        folder: String? = null,
        reach: String? = null,
        paused: Boolean? = null
    ): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val cur = findTeam(nameOrId) ?: error("No team called \"$nameOrId\".")
        val leadId = if (lead != null && lead.isNotBlank()) findMember(lead)?.id ?: error("Member \"$lead\" not found.") else cur.lead
        val members = if (leadId != null && leadId !in cur.members) cur.members + leadId else cur.members
        val nextReach = reach?.trim()?.lowercase()?.takeIf { it == "leads" || it == "everyone" } ?: cur.reach
        val updated = cur.copy(
            name = newName?.trim()?.ifBlank { cur.name } ?: cur.name,
            purpose = purpose?.trim() ?: cur.purpose,
            lead = leadId,
            members = members,
            folder = if (folder != null) folder.trim().ifBlank { null } else cur.folder,
            reach = nextReach,
            paused = paused ?: cur.paused
        )
        c.updateTeam(updated).getOrThrow()
        "Updated team \"${updated.name}\" (id=${updated.id}, lead=${c.member(updated.lead)?.name ?: "none"}, paused=${updated.paused})."
    }

    /** Add one or more members to an existing team. */
    fun addMembersToTeam(teamNameOrId: String, memberNames: List<String>, makeLead: Boolean = false): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val cur = findTeam(teamNameOrId) ?: error("No team called \"$teamNameOrId\".")
        val addIds = memberNames.map { raw -> findMember(raw)?.id ?: error("Member \"$raw\" not found.") }
        val merged = (cur.members + addIds).distinct()
        val nextLead = if (makeLead && addIds.isNotEmpty()) addIds.first() else (cur.lead ?: merged.firstOrNull())
        c.updateTeam(cur.copy(members = merged, lead = nextLead)).getOrThrow()
        "Updated team \"${cur.name}\" members: ${merged.mapNotNull { c.member(it)?.name }.joinToString()} (lead=${c.member(nextLead)?.name ?: "none"})."
    }

    /** Remove a member from an existing team. */
    fun removeMemberFromTeam(teamNameOrId: String, memberNameOrId: String): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val cur = findTeam(teamNameOrId) ?: error("No team called \"$teamNameOrId\".")
        val m = findMember(memberNameOrId) ?: error("No member called \"$memberNameOrId\".")
        val nextMembers = cur.members.filterNot { it == m.id }
        val nextLead = if (cur.lead == m.id) nextMembers.firstOrNull() else cur.lead
        c.updateTeam(cur.copy(members = nextMembers, lead = nextLead)).getOrThrow()
        "Removed ${m.name} from team \"${cur.name}\". Remaining: ${nextMembers.mapNotNull { c.member(it)?.name }.joinToString().ifBlank { "none" }}."
    }

    /** Delete a team by name or id (members remain). */
    fun deleteTeam(nameOrId: String): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val cur = findTeam(nameOrId) ?: error("No team called \"$nameOrId\".")
        c.deleteTeam(cur.id)
        "Deleted team \"${cur.name}\"."
    }

    /** Create an ad-hoc group chat with selected members. */
    fun createGroup(title: String, memberNames: List<String>, host: String? = null): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val ids = memberNames.map { raw -> findMember(raw)?.id ?: error("Member \"$raw\" not found.") }
        val hostId = host?.takeIf { it.isNotBlank() }?.let { findMember(it)?.id ?: error("Host member \"$it\" not found.") }
        val chat = c.createGroup(title, ids, hostId).getOrThrow()
        "Created group chat \"${chat.title}\" (id=${chat.id}) with ${chat.memberIds.mapNotNull { c.member(it)?.name }.joinToString()}."
    }

    /** Pause or resume one team, or all teams if [team] is blank. */
    fun setPaused(paused: Boolean, team: String? = null): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        if (team.isNullOrBlank()) {
            c.setPausedAll(paused)
            if (paused) "Paused all Teams activity." else "Resumed all Teams activity."
        } else {
            val t = findTeam(team) ?: error("No team called \"$team\".")
            c.setTeamPaused(t.id, paused)
            if (paused) "Paused team \"${t.name}\"." else "Resumed team \"${t.name}\"."
        }
    }

    /** List Teams tasks (open by default, or all). */
    fun listTasks(includeSettled: Boolean = false, limit: Int = 25): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val tasks = c.db.tasks().let { all -> if (includeSettled) all else all.filter { !it.settled } }.take(limit.coerceIn(1, 100))
        if (tasks.isEmpty()) return@runCatching if (includeSettled) "No Teams tasks found." else "No open Teams tasks."
        buildString {
            tasks.forEach { t ->
                appendLine("- #${t.num} [id=${t.id}] \"${t.title}\" · owner=${TaskEngine.nameOf(t.owner)} · status=${TaskEngine.statusWord(t.status)} · attempts=${t.attempts}")
            }
        }.trim()
    }

    /** Cancel/stop, retry, or reassign a Teams task. */
    fun controlTask(idOrNum: String, action: String, to: String? = null): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val t = findTask(idOrNum) ?: error("No task \"$idOrNum\". Call jarvis_teams_list_tasks for ids.")
        when (action.trim().lowercase()) {
            "stop", "cancel" -> {
                TaskEngine.cancel(t.id)
                "Cancelled task #${t.num} \"${t.title}\"."
            }
            "retry", "resume" -> {
                TaskEngine.retry(t.id)
                "Retrying task #${t.num} \"${t.title}\"."
            }
            "reassign" -> {
                val targetKey = to?.takeIf { it.isNotBlank() } ?: error("to is required for reassign")
                val target = findTeam(targetKey)?.id ?: findMember(targetKey)?.id ?: error("No member or team called \"$targetKey\".")
                TaskEngine.reassign(t.id, target).getOrThrow()
                "Reassigned task #${t.num} \"${t.title}\" to ${TaskEngine.nameOf(target)}."
            }
            else -> error("Unknown action \"$action\". Use stop, retry, or reassign.")
        }
    }

    /** Idempotently deploy a bundled team blueprint (default: assets/blueprints/omega-squad.json). */
    fun applyBlueprint(context: android.content.Context, assetPath: String = "blueprints/omega-squad.json"): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        val raw = context.assets.open(assetPath).bufferedReader().use { it.readText() }
        val root = org.json.JSONObject(raw)
        var createdMembers = 0
        var skippedMembers = 0
        root.optJSONArray("members")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val name = m.optString("name").trim()
                if (name.isEmpty()) continue
                if (findMember(name) != null) { skippedMembers++; continue }
                createMember(
                    name = name,
                    agent = m.optString("agent").ifBlank { "agy" },
                    role = m.optString("role"),
                    about = m.optString("about"),
                    model = m.optString("model"),
                    workModel = m.optString("work_model"),
                    soul = m.optString("soul"),
                    access = m.optString("access").ifBlank { Access.EDIT }
                ).getOrThrow()
                createdMembers++
            }
        }
        var createdTeams = 0
        var skippedTeams = 0
        root.optJSONArray("teams")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val name = t.optString("name").trim()
                if (name.isEmpty()) continue
                if (findTeam(name) != null) { skippedTeams++; continue }
                val membersArr = t.optJSONArray("members")
                val names = membersArr?.let { ma -> (0 until ma.length()).map { ma.optString(it) } }.orEmpty()
                createTeam(
                    name = name,
                    purpose = t.optString("purpose"),
                    lead = t.optString("lead").ifBlank { null },
                    memberNames = names
                ).getOrThrow()
                createdTeams++
            }
        }
        root.optJSONObject("company")?.let { comp ->
            val cur = c.company.value
            val updated = cur.copy(
                routinesOn = comp.optBoolean("routines_on", cur.routinesOn),
                catchUpMissed = comp.optBoolean("catch_up_missed", cur.catchUpMissed),
                autoResumeHeld = comp.optBoolean("auto_resume_held", cur.autoResumeHeld),
                workingAtOnce = comp.optInt("working_at_once", cur.workingAtOnce).coerceIn(1, 6),
                dayTurnCap = comp.optInt("day_turn_cap", cur.dayTurnCap).coerceAtLeast(0),
                morning = MorningSummary(
                    on = comp.optBoolean("morning_on", cur.morning.on),
                    at = comp.optString("morning_at").ifBlank { cur.morning.at }
                )
            )
            c.saveCompany(updated)
        }
        "Blueprint applied: +$createdMembers members ($skippedMembers existed), +$createdTeams teams ($skippedTeams existed)."
    }

    /** The user's request to [to] (a member or team): as a task (default) or a message. Returns at once. */
    fun send(to: String, text: String, asTask: Boolean, title: String?): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        require(text.isNotBlank()) { "text is empty" }
        val team = findTeam(to)
        val member = if (team == null) findMember(to) else null
        require(team != null || member != null) { "Nobody and no team is called \"$to\". Members: ${c.members.value.joinToString { it.name }}." }
        val chat = (team?.id ?: member?.teams?.firstOrNull())?.let { tid -> c.chats().firstOrNull { it.kind == ChatKind.TEAM && it.teamId == tid } }
        if (asTask) {
            val t = TaskEngine.create(TaskEngine.NewTask(requester = "user", requesterSession = null, to = team?.id ?: member!!.id,
                title = title.orEmpty(), brief = text.trim(), cardChat = chat?.id, userWords = text.trim())).getOrThrow()
            "Task #${t.num} \"${t.title}\" given to ${TaskEngine.nameOf(t.owner)}" +
                (chat?.let { " (its card and report are in the ${it.title} chat)" } ?: " (its report is on the task page in Teams)") + "."
        } else if (team != null) {
            val ch = chat ?: error("${team.name} has no team chat")
            ChatEngine.postUser(ch.id, text.trim())
            "Posted in the ${ch.title} chat; ${c.member(team.lead)?.name ?: "the lead"} answers there."
        } else {
            val m = member!!
            c.scope.launch { runCatching { c.dm(m.id, text.trim(), listed = true) } }
            "Sent to ${m.name} in their DM; the answer shows there (and as a notification per the user's settings)."
        }
    }

    /** Answers one Needs-you item ([action]: approve / deny / always / accept / no / answer / allow / decline / raise / wait). */
    fun answer(id: String, action: String, text: String?): Result<String> = runCatching {
        val item = TeamNeeds.items.value.firstOrNull { it.id == id } ?: error("No such item (it may be answered already). Call jarvis_teams for the list.")
        TeamNeeds.answer(item, action.trim().lowercase(), text?.takeIf { it.isNotBlank() })
        "Done."
    }
}
