package ai.antigem.data.jarvis

import ai.antigem.data.audio.speech.VoiceProvider

import android.content.Context
import ai.antigem.i18n.L
import ai.antigem.data.agent.ChatCompletionMonitor
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * jarvis_mcp: lets the model drive the AntiGem app directly (no tapping or scrolling): its voice, tasks it manages in their
 * own chats, chats of both agents, models and chat settings, approvals, screens and settings pages, the IDE's projects and
 * files, app help and configuration, usage, and Jarvis' own memory. Served by AndroidLocalBridgeServer at /jarvis. All
 * state is read and changed through the app's own objects.
 */
object JarvisMcp {

    const val INSTRUCTIONS = "Jarvis controls the AntiGem app and leads teams of sub-agents. The first message of a Jarvis chat " +
        "has the full guide and tool list; jarvis_help repeats it. Call these tools directly by name (no searching, no config reading). " +
        "In the voice chat everything the user should hear goes through jarvis_speak; in a Jarvis text chat you write normal replies. " +
        "Big jobs go to jarvis_task_start (its own watched chat, optionally a team); pass your manager_id. Never wait or poll for tasks: " +
        "end your turn, the app reports back with a <jarvis_events> message. Keep multi-step work in jarvis_mission_set / jarvis_mission_update. " +
        "App help: jarvis_app_guide, jarvis_get_config, jarvis_open_settings. Ask before deleting anything."

    private const val POLL_STOP = "Stop polling. The task is still working, and checking again will not make it faster. END YOUR TURN now " +
        "(start any other independent task first): the app sends you a <jarvis_events> message the moment it finishes, fails or needs you."

    private const val NEED_ID = "Pass manager_id: it is in the [Jarvis] note at the top of your latest message (\"voice\" in the voice chat). " +
        "Several Jarvis chats are working right now, so I can't tell which one is calling."

    /** Tools that act for one Jarvis chat (start, steer or stop its work): they must know for certain which chat calls. */
    private val ACTING = setOf(
        "jarvis_task_start", "jarvis_task_reply", "jarvis_task_answer", "jarvis_task_stop", "jarvis_task_close",
        "jarvis_mission_set", "jarvis_mission_update", "jarvis_team_create", "jarvis_team_delete", "jarvis_resolve_permission",
        "jarvis_send_to_chat", "jarvis_new_chat", "jarvis_stop_all", "jarvis_stop_chat", "jarvis_new_session", "jarvis_delete_chat",
        "jarvis_set_model"
    )

    /** What the voice chat may still do while the phone is locked: talk, nothing else. */
    private val TALK_ONLY = setOf("jarvis_speak", "jarvis_ask", "jarvis_status", "jarvis_ignore", "jarvis_help")

    private const val LOCKED = "The phone is locked, so right now Jarvis can only talk: nothing was done. Whoever is speaking may not be " +
        "the user. Tell them to unlock the phone first, then ask again."

    private const val NO_WAIT_NOTE = "Do not wait, sleep or poll. Start any other independent tasks now, tell the user briefly, then END YOUR TURN: " +
        "results come back to you as a <jarvis_events> message."

    private const val DEFAULT_LIMIT = 15
    private const val MAX_LIMIT = 50

    // ---------------- schema helpers

    private fun prop(type: String, description: String, enum: List<String>? = null) = JSONObject().apply {
        put("type", type); put("description", description)
        enum?.let { put("enum", JSONArray(it)) }
    }

    private fun tool(name: String, description: String, required: List<String> = emptyList(), vararg props: Pair<String, JSONObject>) = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("inputSchema", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
            if (required.isNotEmpty()) put("required", JSONArray(required))
        })
    }

    private val chatId = "id" to prop("string", "Chat id from jarvis_list_chats (default: the chat on screen)")
    private val taskId = "id" to prop("string", "Task id (from the context note, jarvis_task_list or jarvis_task_start; the first 8 characters are enough)")
    private val limit = "limit" to prop("integer", "Entries per page, 1-$MAX_LIMIT (default $DEFAULT_LIMIT)")
    private val offset = "offset" to prop("integer", "Entries to skip (default 0)")
    private val managerId = "manager_id" to prop("string", "Your manager id, from the [Jarvis] note at the top of your messages (\"voice\" in the voice chat). The news of your tasks comes back to that chat.")

    fun tools(): JSONArray = JSONArray().apply {
        // ---- voice
        put(tool("jarvis_speak",
            "Say something to the user out loud (in quiet mode it is shown instead). This is the only way the user hears you. One to three short sentences, " +
                "no markdown, code or paths. Returns at once; later calls are spoken in order.",
            listOf("text"),
            "text" to prop("string", "What to say"), managerId,
            "listen_after" to prop("boolean", "true whenever your words invite a reply (a question, an offer like \"Want me to run it?\", a choice, a confirmation): " +
                "the microphone opens and the answer comes as the user's next message. false for a final statement. Omitted: listens only if the text ends with a question mark."),
            "wait" to prop("boolean", "Return only after it has been said (default false)")))
        put(tool("jarvis_ask",
            "Ask the user a question out loud and wait for the spoken answer (up to about 45 seconds). Returns the answer text, or \"no answer\". " +
                "Use it before destructive or ambiguous actions, and whenever you are not sure what the user wants.",
            listOf("question"),
            "question" to prop("string", "The question, short and answerable with a few words"),
            "timeout_seconds" to prop("integer", "How long to wait, 5-90 (default 45)"), managerId))
        put(tool("jarvis_status",
            "Show a short live status on the Jarvis card (2 to 6 words, e.g. \"Checking the build\"). Call it BEFORE every longer step so the user " +
                "sees progress. Silent unless speak=true. Returns at once.",
            listOf("text"),
            "text" to prop("string", "What you are doing now, present tense, 2-6 words"),
            "speak" to prop("boolean", "Also say it out loud (only if the user enabled spoken progress)"), managerId))
        put(tool("jarvis_ignore",
            "The words were not meant for you (the user talking to someone else, the TV, background speech): stay silent and stop listening. Call nothing else.",
            emptyList(), "reason" to prop("string", "A few words why (shown to the user)")))
        put(tool("jarvis_help",
            "Repeat the Jarvis guide and the full tool list (when your first message was compacted away or you are unsure how to do something).",
            emptyList()))
        // ---- Teams: the user's AI members and teams (docs/teams), only when the user asks for it
        put(tool("jarvis_teams",
            "The user's Teams (AI members working as colleagues): members with role, agent and what they do now, teams, open tasks, and what " +
                "waits on the user (Needs you, with ids). Read it before handing something to a member or team, or to read Needs you aloud.",
            emptyList()))
        put(tool("jarvis_teams_send",
            "Hand the user's request to a Teams member or team (when the user names one, e.g. \"ask Backend to…\"). as=task (default): a task " +
                "with a report in the team's chat; as=message: to a team, posted in its chat for the lead; to a member, a message in their DM. " +
                "Returns at once; results show in Teams, don't wait for them.",
            listOf("to", "text"),
            "to" to prop("string", "A member's or team's name"),
            "text" to prop("string", "What the user wants, complete on its own, in the user's words where possible"),
            "as" to prop("string", "task (default) or message", listOf("task", "message")),
            "title" to prop("string", "A short task title (optional)")))
        put(tool("jarvis_teams_answer",
            "Answer one Teams Needs-you item (ids from jarvis_teams) with the user's decision: approve, deny, always (approve and remember for " +
                "that member), accept / no (suggestions), answer (text = the answer). Only with the user's clear words.",
            listOf("id", "action"),
            "id" to prop("string", "The item id from jarvis_teams"),
            "action" to prop("string", "approve, deny, always, accept, no or answer"),
            "text" to prop("string", "The answer or a note (optional)")))
        put(tool("jarvis_teams_create_member",
            "Create a new AI member in AntiGem's Teams feature with a role, agent CLI, model, access level, and optional SOUL.md instructions.",
            listOf("name", "agent"),
            "name" to prop("string", "Unique one-word member name (e.g. Backend, Reviewer, Designer)"),
            "agent" to prop("string", "Agent CLI: claude, agy, opencode, codex or dsh", listOf("claude", "agy", "opencode", "codex", "dsh")),
            "role" to prop("string", "Short role title (e.g. \"Android Engineer\")"),
            "about" to prop("string", "Short description of what this member specializes in"),
            "model" to prop("string", "Optional model ID override for chats"),
            "effort" to prop("string", "Optional effort/thinking level override"),
            "work_model" to prop("string", "Optional model ID override for tasks"),
            "work_effort" to prop("string", "Optional effort override for tasks"),
            "access" to prop("string", "Permission level: talk, read, edit (default), auto, or full", listOf("talk", "read", "edit", "auto", "full")),
            "folder" to prop("string", "Optional default project folder path"),
            "soul" to prop("string", "Optional SOUL.md persona & working instructions")))
        put(tool("jarvis_teams_update_member",
            "Update an existing Teams member's name, role, agent, model, effort, access level, folder, paused state, or SOUL.md instructions.",
            listOf("member"),
            "member" to prop("string", "Current member name or id"),
            "new_name" to prop("string", "Optional new one-word name"),
            "agent" to prop("string", "Optional new agent CLI: claude, agy, opencode, codex or dsh"),
            "role" to prop("string", "Optional new role"),
            "about" to prop("string", "Optional new about description"),
            "model" to prop("string", "Optional new chat model ID"),
            "effort" to prop("string", "Optional new effort level"),
            "access" to prop("string", "Optional new access level: talk, read, edit, auto, or full"),
            "folder" to prop("string", "Optional new folder path"),
            "paused" to prop("boolean", "Optional paused flag"),
            "soul" to prop("string", "Optional replacement SOUL.md instructions")))
        put(tool("jarvis_teams_delete_member",
            "Delete a Teams member by name or id.",
            listOf("member"),
            "member" to prop("string", "Member name or id")))
        put(tool("jarvis_teams_create_team",
            "Create a real team in AntiGem's Teams feature (auto-creates its team chat). Create members first with jarvis_teams_create_member if they don't exist.",
            listOf("name"),
            "name" to prop("string", "Unique team name (e.g. \"Android Core\")"),
            "purpose" to prop("string", "What this team owns and builds"),
            "lead" to prop("string", "Optional lead member name or id"),
            "members" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Member names or ids to include")))
        put(tool("jarvis_teams_update_team",
            "Update a team's name, purpose, lead, folder, reach (leads/everyone), or paused state.",
            listOf("team"),
            "team" to prop("string", "Current team name or id"),
            "new_name" to prop("string", "Optional new team name"),
            "purpose" to prop("string", "Optional new purpose"),
            "lead" to prop("string", "Optional new lead member name or id"),
            "folder" to prop("string", "Optional default project folder"),
            "reach" to prop("string", "leads or everyone", listOf("leads", "everyone")),
            "paused" to prop("boolean", "Optional paused flag")))
        put(tool("jarvis_teams_add_member",
            "Add one or more existing members to a team.",
            listOf("team", "members"),
            "team" to prop("string", "Team name or id"),
            "members" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Member names or ids to add"),
            "make_lead" to prop("boolean", "Make the first added member the team lead")))
        put(tool("jarvis_teams_remove_member",
            "Remove a member from a team.",
            listOf("team", "member"),
            "team" to prop("string", "Team name or id"),
            "member" to prop("string", "Member name or id")))
        put(tool("jarvis_teams_delete_team",
            "Delete a team by name or id (members remain).",
            listOf("team"),
            "team" to prop("string", "Team name or id")))
        put(tool("jarvis_teams_create_group",
            "Create an ad-hoc group chat with selected Teams members.",
            listOf("title", "members"),
            "title" to prop("string", "Group chat title"),
            "members" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Member names or ids"),
            "host" to prop("string", "Optional host member name or id")))
        put(tool("jarvis_teams_pause",
            "Pause or resume one team, or all Teams activity if team is omitted.",
            listOf("paused"),
            "paused" to prop("boolean", "true to pause, false to resume"),
            "team" to prop("string", "Optional team name or id")))
        put(tool("jarvis_teams_list_tasks",
            "List Teams tasks (open by default, or all including settled).",
            emptyList(),
            "include_settled" to prop("boolean", "Include completed/cancelled tasks"),
            "limit" to prop("integer", "Max tasks to return (default 25)")))
        put(tool("jarvis_teams_control_task",
            "Stop/cancel, retry, or reassign a Teams task by number (#12) or id.",
            listOf("id", "action"),
            "id" to prop("string", "Task number or id"),
            "action" to prop("string", "stop, retry, or reassign", listOf("stop", "retry", "reassign")),
            "to" to prop("string", "Target member or team name/id (required for reassign)")))
        put(tool("jarvis_teams_apply_blueprint",
            "Idempotently deploy a bundled Teams blueprint (default: blueprints/omega-squad.json with 6 specialized members, Omega Squad team, and company autonomy settings).",
            emptyList(),
            "asset_path" to prop("string", "Optional asset path (default blueprints/omega-squad.json)")))
        put(tool("jarvis_android_status",
            "Check native Android control readiness (Accessibility service, Shizuku/ADB shell access, virtual screen) directly from Jarvis.",
            emptyList()))
        put(tool("jarvis_android_ui_tree",
            "Read the Android UI accessibility tree directly from Jarvis. Defaults to compact=true for fast low-token output. Respects Private Space guards.",
            emptyList(),
            "filter" to prop("string", "Optional substring filter"),
            "all_windows" to prop("boolean", "Include all visible windows"),
            "max_elements" to prop("integer", "Max elements to return (default 200)"),
            "compact" to prop("boolean", "Compact token-saving format (default true)"),
            "screen" to prop("string", "main or virtual (default: virtual when enabled)")))
        put(tool("jarvis_android_batch",
            "Run a fast sequence of native Android actions in ONE round-trip directly from Jarvis (tap, type_text, scroll, swipe, global_action, press_key, launch_app, wait_for, sleep). Respects Private Space guards.",
            listOf("actions"),
            "actions" to JSONObject().put("type", "array").put("description", "Ordered list of {tool, args} steps"),
            "continue_on_error" to prop("boolean", "Keep running remaining steps on error (default false)"),
            "return_tree" to prop("boolean", "Return the updated UI tree at the end (default true)"),
            "compact" to prop("boolean", "Compact UI tree format (default true)"),
            "screen" to prop("string", "main or virtual (default: virtual when enabled)")))
        // ---- tasks (Jarvis as a manager)
        put(tool("jarvis_task_start",
            "Start a big, independent job as a TASK in its own new chat that the phone watches for you (a build, a refactor, a bug fix, a long " +
                "investigation), optionally done by one of your teams. Start all independent tasks in the same turn. Never wait for it: the app " +
                "sends you a <jarvis_events> message when it finishes, fails, gets stuck, needs an approval or asks something. Do quick things " +
                "yourself instead. Returns the task id.",
            listOf("goal"),
            "goal" to prop("string", "Full instructions for the task's agent: what to do, where, constraints, how to verify and what to report back"),
            "title" to prop("string", "Short name, 2-5 words (e.g. \"Release build\")"),
            "team" to prop("string", "One of your teams (jarvis_team_create): its agent, model, project and role are used unless given here"),
            "agent" to prop("string", "claude, agy, opencode, codex or dsh (default: the team's, else the app's new-chat agent). OpenCode runs any provider's models (OpenAI-compatible, NVIDIA, Groq, free models); Codex is OpenAI's agent on the user's ChatGPT plan; dsh is DeepSeek Harness (the user's API keys and own endpoints)", listOf("claude", "agy", "opencode", "codex", "dsh")),
            "model" to prop("string", "Model id or part of its name (default: the team's, else the agent's default)"),
            "effort" to prop("string", "Reasoning effort / thinking level for claude (low, medium, high, xhigh, max), codex (e.g. low, medium, high, xhigh) or dsh (the model's own levels, e.g. off, low, medium, high, max); default: the model's default. AGY has a model per thinking level: choose it with model instead"),
            "project" to prop("string", "Project name or path to work in (default: the team's, else the active project)"),
            "open" to prop("boolean", "Also show the chat on screen (default false)"), managerId))
        put(tool("jarvis_task_list", "Your tasks: state (starting, running, waiting for approval, asking a question, no progress, done, failed, stopped), team, age and last note. Not for polling: the news comes to you by itself.",
            emptyList(), "include_finished" to prop("boolean", "Also list finished tasks (default true)"),
            "scope" to prop("string", "mine (default: the tasks of your chat) or all", listOf("mine", "all")), limit, managerId))
        put(tool("jarvis_task_get", "One task in detail: goal, state, last note, and its latest reply or progress. Use it for \"how is X going?\" or to understand a failure; not to poll a running task. " +
            "For a finished task's whole reply use jarvis_read_chat(id, role=\"assistant\", limit=1, max_chars=30000).",
            listOf("id"), taskId, "messages" to prop("integer", "Also include this many of its newest messages (default 3, 0-10)"),
            "max_chars" to prop("integer", "Cut each of those messages to this length (default 600, up to 30000)"), managerId))
        put(tool("jarvis_task_reply",
            "Send the task a follow-up, a correction or a new direction (\"also run the tests\", \"use the other API\"). The task keeps its context, so " +
                "fixes and next steps of the same work go here. With interrupt=true a task that is still working is stopped first and then gets this message.",
            listOf("id", "message"), taskId, "message" to prop("string", "What to tell the task's agent"),
            "interrupt" to prop("boolean", "Stop the running task first (default false)"), managerId))
        put(tool("jarvis_task_answer", "Answer the multiple-choice question a task is asking (option number, option name, or free text; \"skip\" lets it decide).",
            listOf("id", "answer"), taskId, "answer" to prop("string", "The answer")))
        put(tool("jarvis_task_stop", "Stop what a task is doing right now.", listOf("id"), taskId))
        put(tool("jarvis_task_open", "Show a task's chat on screen.", listOf("id"), taskId))
        put(tool("jarvis_task_close", "Stop watching a task and remove it from the list (the chat itself stays).", listOf("id"), taskId))
        // ---- missions and teams (the manager's memory, repeated to it with every message)
        put(tool("jarvis_mission_set",
            "Start (or replace) your mission for a job with several steps: the goal, how you know it is done, and the steps. The app keeps it and " +
                "repeats it to you in every message, so you never lose track, and shows it to the user.",
            listOf("goal"),
            "goal" to prop("string", "What the whole job must achieve"),
            "done_when" to prop("string", "Concrete criteria for done (e.g. \"the build passes, all tests green, the feature works on the login screen\")"),
            "steps" to prop("string", "The plan, one step per line"),
            "autopilot" to prop("boolean", "Keep going until done: the app nudges you whenever you stop while the mission is unfinished and nothing runs"),
            managerId))
        put(tool("jarvis_mission_update",
            "Update your mission: a step's status (todo, doing, done, blocked) and note, new steps, the mission's status (active, done, paused), autopilot, notes.",
            emptyList(),
            "step" to prop("integer", "Step number to change"),
            "step_status" to prop("string", "New status of that step", listOf("todo", "doing", "done", "blocked")),
            "note" to prop("string", "Short note on that step (result, blocker)"),
            "add_steps" to prop("string", "New steps to append, one per line"),
            "status" to prop("string", "The mission's status: done only when done_when is met", listOf("active", "done", "paused")),
            "autopilot" to prop("boolean", "Turn autopilot on or off"),
            "notes" to prop("string", "Notes to keep with the mission (decisions, findings); replaces the earlier notes"),
            managerId))
        put(tool("jarvis_mission_get", "Your mission, its steps, your teams and your tasks (the same brief that comes with every message).", emptyList(), managerId))
        put(tool("jarvis_team_create",
            "Create or change a team: a named role that tasks can be given to (e.g. builders: claude, implement with tests; reviewers: agy, review " +
                "the diff and run the tests). jarvis_task_start(team=…) then uses its agent, model, project and role.",
            listOf("name"),
            "name" to prop("string", "Team name, one or two words"),
            "agent" to prop("string", "claude, agy, opencode, codex or dsh (default: the app's new-chat agent)", listOf("claude", "agy", "opencode", "codex", "dsh")),
            "model" to prop("string", "Model id or part of its name (default: the agent's default)"),
            "role" to prop("string", "What this team does and how it should work and report (sent with each of its tasks)"),
            "project" to prop("string", "Project name or path the team works in (default: the active project at the time)"),
            managerId))
        put(tool("jarvis_team_list", "Your teams with their agent, model, project and role, and how many of their tasks are running.", emptyList(), managerId))
        put(tool("jarvis_team_delete", "Remove one of your teams (its tasks keep running).", listOf("name"), "name" to prop("string", "Team name"), managerId))
        // ---- everyday
        put(tool("jarvis_set_timer",
            "Set a timer that Jarvis announces out loud when it ends (cooking, laundry, breaks). Give seconds or minutes.",
            emptyList(),
            "minutes" to prop("number", "Length in minutes (can be fractional)"),
            "seconds" to prop("integer", "Length in seconds (added to minutes)"),
            "label" to prop("string", "What it is for, e.g. pasta")))
        put(tool("jarvis_list_timers", "The running timers and how long each has left.", emptyList()))
        put(tool("jarvis_cancel_timer", "Cancel a timer by id (from jarvis_list_timers), or all of them.", emptyList(),
            "id" to prop("integer", "Timer id"), "all" to prop("boolean", "Cancel every timer")))
        put(tool("jarvis_get_health",
            "Is everything up? The IDE bridge, the Antigravity hub, Claude Code (installed, signed in), the file server and the Jarvis voice.",
            emptyList()))
        put(tool("jarvis_open_url", "Open a web page in the in-app browser and show it. Use the browser tools afterwards to read or click on it.",
            listOf("url"), "url" to prop("string", "Address, e.g. https://example.com"),
            "new_tab" to prop("boolean", "Open in a new tab (default true)")))
        put(tool("jarvis_stop_all",
            "Emergency stop: silence Jarvis, drop queued messages, and stop the Jarvis chat's current work (tasks keep running). Use when the user says stop or cancel.", emptyList()))
        // ---- state and app help
        put(tool("jarvis_get_state",
            "Where the user is and what is going on: the screen, the IDE project and open files, the chat on screen, tasks, running chats, " +
                "approvals waiting, and Jarvis' own mode. The context note of each message already has most of this."))
        put(tool("jarvis_app_guide",
            "How to use AntiGem: where a setting is, how to add an MCP server, sign in, use the terminal, IDE, git, browser, notes, plugins, " +
                "server mode, Jarvis' own features, troubleshooting. Give a topic or the user's words.",
            listOf("topic"), "topic" to prop("string", "A topic (overview, settings, agents, claude, antigravity, mcp, plugins, terminal, ide, browser, notes, appearance, backups, server_mode, jarvis, tasks, troubleshooting) or words")))
        put(tool("jarvis_get_config",
            "The user's configuration: agents, Claude Code and Antigravity accounts and policies, MCP servers of both agents, Jarvis settings, look, projects.",
            emptyList(), "area" to prop("string", "What to read (default overview)", listOf("overview", "agents", "claude", "antigravity", "mcp", "jarvis", "appearance", "projects"))))
        put(tool("jarvis_open_settings", "Show a settings page (e.g. jarvis, appearance, mcp, claude, agents, servers, terminal, commands, github, gitlab).",
            listOf("section"), "section" to prop("string", "Settings page name (jarvis_app_guide topic settings lists them)")))
        put(tool("jarvis_get_usage",
            "Plan usage: the 5-hour window and the 7-day window with percent used, percent left and when each resets (Claude Code and Antigravity), " +
                "Codex's plan limits (primary and secondary windows), plus context use and cost of the Claude chat on screen. Always name both windows when answering.",
            emptyList(),
            "agent" to prop("string", "Which agent (default all)", listOf("all", "claude", "agy", "codex")),
            "refresh" to prop("boolean", "Fetch fresh numbers first (default true)")))
        // ---- chats
        put(tool("jarvis_list_chats",
            "List chats of Claude Code, Antigravity, OpenCode, Codex and DeepSeek Harness, newest first, with paging. Jarvis' own hidden chats are left out unless asked for.",
            emptyList(),
            "agent" to prop("string", "Only this agent", listOf("all", "claude", "agy", "opencode", "codex", "dsh")),
            "running" to prop("boolean", "Only chats that are working right now"),
            "project" to prop("string", "Only chats of a project (part of its name or path)"),
            "query" to prop("string", "Words in the title"),
            "sort" to prop("string", "Order (default updated_desc)", listOf("updated_desc", "updated_asc", "created_desc", "title_asc")),
            "include_jarvis" to prop("boolean", "Also list Jarvis' own chats (default false)"),
            limit, offset,
            "page" to prop("integer", "1-based page number, instead of offset")))
        put(tool("jarvis_get_chat",
            "Status of one chat: running or idle, agent, model, project, waiting approvals and a preview of the last messages.",
            emptyList(), chatId))
        put(tool("jarvis_read_chat",
            "Read what is inside a chat (also a task's chat: its id is the task id), in pages. By default the newest messages first (from_end=true). " +
                "A message longer than max_chars is cut (it then says chars and cut=true); for a task's whole last reply use role=\"assistant\", limit=1, max_chars=30000. " +
                "Summarize for the user; do not read it out word for word.",
            emptyList(), chatId, limit, offset,
            "from_end" to prop("boolean", "Count from the newest message (default true)"),
            "role" to prop("string", "Only these messages", listOf("all", "user", "assistant")),
            "include_tools" to prop("boolean", "Include the tool calls each reply made (default false)"),
            "max_chars" to prop("integer", "Cut each message to this length (default 800, up to 30000)")))
        put(tool("jarvis_search_chats",
            "Find chats by title; with deep=true also look inside the most recent chats.",
            listOf("query"),
            "query" to prop("string", "Words to find"),
            "deep" to prop("boolean", "Also search message text of the 12 newest chats (slower)"),
            limit))
        put(tool("jarvis_new_chat",
            "Start a new chat. With a message it runs as a watched task (same as jarvis_task_start); without one an empty chat opens on screen. " +
                "Use it only when the user asked for a new chat; prefer jarvis_task_start for delegated work.",
            emptyList(),
            "agent" to prop("string", "claude, agy, opencode, codex or dsh (default: the app's current new-chat agent)", listOf("claude", "agy", "opencode", "codex", "dsh")),
            "message" to prop("string", "The first message / task"),
            "model" to prop("string", "Model id or name (default: the agent's default)"),
            "effort" to prop("string", "Reasoning effort / thinking level for claude (low, medium, high, xhigh, max), codex (e.g. low, medium, high, xhigh) or dsh (the model's own levels, e.g. off, low, medium, high, max); default: the model's default. AGY has a model per thinking level: choose it with model instead"),
            "project" to prop("string", "Project name or path to work in (default: the active project)"),
            "open" to prop("boolean", "Also show the chat on screen (default false)")))
        put(tool("jarvis_send_to_chat",
            "Send a message to ANOTHER existing chat (it then becomes a watched task). Use it ONLY when the user told you to (\"tell the build chat to run the tests\") " +
                "or the request clearly continues exactly what that chat is working on. NEVER for general questions or anything you can do yourself, " +
                "and never for a chat that is running.",
            listOf("id", "message", "reason"),
            chatId, "message" to prop("string", "The message"),
            "reason" to prop("string", "Why this goes to that chat", listOf("user_named_this_chat", "continues_that_chats_work")), managerId))
        put(tool("jarvis_stop_chat", "Stop what a chat is doing right now.", emptyList(), chatId))
        put(tool("jarvis_open_chat", "Show a chat on screen (switches to the chat screen).", listOf("id"), chatId))
        put(tool("jarvis_rename_chat", "Rename a Claude Code chat.", listOf("id", "title"), chatId, "title" to prop("string", "New title")))
        put(tool("jarvis_fork_chat", "Copy a chat into a new one that continues from the same point.", listOf("id"), chatId))
        put(tool("jarvis_delete_chat",
            "Delete a chat for good. Ask the user with jarvis_ask first and pass confirm=true only after they said yes.",
            listOf("id", "confirm"), chatId, "confirm" to prop("boolean", "Must be true")))
        // ---- models and chat settings
        put(tool("jarvis_list_models",
            "Models available to each agent, marking the selected one.",
            emptyList(), "agent" to prop("string", "Which agent (default the chat on screen, or all)", listOf("all", "claude", "agy", "opencode", "codex", "dsh"))))
        put(tool("jarvis_set_model",
            "Change the model. With id it changes that chat or task (also one that is not on screen); without id scope=screen changes the chat on screen, " +
                "scope=jarvis the model of the Jarvis chat itself. The model can be a part of its name. Applies to the chat's next message.",
            listOf("model"),
            "id" to prop("string", "Chat or task id to change"),
            "model" to prop("string", "Model id or part of its name, e.g. opus, sonnet, flash"),
            "scope" to prop("string", "screen (default) or jarvis", listOf("screen", "jarvis"))))
        put(tool("jarvis_set_effort",
            "Set the reasoning effort (thinking level) of a Claude Code or Codex chat: with id that chat or task, without id the chat on screen. " +
                "Applies to the chat's next message. (AGY has a model per thinking level: use jarvis_set_model.)",
            listOf("level"),
            "level" to prop("string", "claude: low, medium, high, xhigh, max; codex: e.g. low, medium, high, xhigh; or default"),
            "id" to prop("string", "Chat or task id to change (default: the chat on screen)")))
        put(tool("jarvis_set_thinking", "Claude Code chat on screen: turn extended thinking on or off.", listOf("enabled"),
            "enabled" to prop("boolean", "true or false")))
        put(tool("jarvis_set_permission_mode",
            "Claude Code chat on screen: how it asks for approval. default = ask for everything, acceptEdits = file edits are allowed, plan = plan only, " +
                "auto = decides itself, dontAsk = no prompts.",
            listOf("mode"), "mode" to prop("string", "The mode", listOf("default", "acceptEdits", "plan", "auto", "dontAsk"))))
        put(tool("jarvis_get_setting", "Read app and Jarvis settings (theme, font size, floating bubble, Jarvis' voice, listening, triggers, look…) with their allowed values.",
            emptyList(), "key" to prop("string", "One key, or omit for all")))
        put(tool("jarvis_set_setting",
            "Change a setting (keys from jarvis_get_setting). Jarvis' own options (keys starting with jarvis_) can always be changed; app settings " +
                "(theme_mode, chat_font_scale, floating_bubble…) only when the user allowed it. Approval and security policies cannot be changed here.",
            listOf("key", "value"),
            "key" to prop("string", "Setting key"), "value" to prop("string", "New value")))
        put(tool("jarvis_list_all_settings",
            "List every live setting known to Jarvis with its current value, allowed values, read-only/changeable flags, and description.",
            emptyList(),
            "only_writable" to prop("boolean", "When true, omit read-only settings"),
            "filter" to prop("string", "Optional substring filter on key or description")))
        put(tool("jarvis_set_settings_batch",
            "Update multiple settings in one call with per-key validation so agents can tune their environment efficiently.",
            listOf("changes"),
            "changes" to JSONObject().put("type", "object").put("description", "Object mapping setting key -> new string value")))
        put(tool("jarvis_settings_history",
            "List recent autonomous settings changes (up to 50) with old/new values and timestamps so you can inspect or roll back.",
            emptyList(),
            "limit" to prop("integer", "Maximum entries to return (default 15, max 50)")))
        put(tool("jarvis_rollback_settings",
            "Undo the most recent autonomous settings change(s) from the audit log.",
            emptyList(),
            "count" to prop("integer", "How many recent changes to roll back (default 1)")))
        put(tool("jarvis_handoff_to_agent",
            "Seamlessly switch an active chat or task mid-flight to another coding agent (e.g. from agy to opencode when quota ends) without losing context. Captures recent transcript, task goal, project folder, and live git status/diff summary, stops the source turn, and resumes on the target agent.",
            listOf("to_agent"),
            "to_agent" to prop("string", "Target agent CLI: claude, agy, opencode, codex or dsh", listOf("claude", "agy", "opencode", "codex", "dsh")),
            "id" to prop("string", "Source chat or task id (defaults to active chat on screen)"),
            "to_model" to prop("string", "Optional target model ID override"),
            "effort" to prop("string", "Optional effort/thinking level override"),
            "reason" to prop("string", "Short reason for handoff (e.g. quota_exhausted, second_opinion, user_request)"),
            "stop_source" to prop("boolean", "Stop the source chat/task before continuing (default true)"),
            "open" to prop("boolean", "Open the new chat on screen (default true)")))
        put(tool("jarvis_sync_shared_skills",
            "Make every installed skill available to ALL 5 coding agents (claude, codex, agy, opencode, dsh) by syncing across all agent skill directories and ~/.agents/skills.",
            emptyList(),
            "overwrite_older" to prop("boolean", "When true, overwrite older SKILL.md copies with the newest version (default true)")))
        put(tool("jarvis_session_list",
            "List unified logical sessions shared across all 5 coding agents (showing every linked agent run).",
            emptyList(),
            "limit" to prop("integer", "Max sessions to return (default 15)")))
        put(tool("jarvis_session_attach",
            "Resume or attach a new agent turn onto an existing shared session ID without losing context.",
            listOf("session_id", "to_agent"),
            "session_id" to prop("string", "Shared session ID from jarvis_session_list"),
            "to_agent" to prop("string", "Target agent CLI: claude, agy, opencode, codex or dsh", listOf("claude", "agy", "opencode", "codex", "dsh")),
            "reason" to prop("string", "Reason for resuming")))
        put(tool("jarvis_memory_put",
            "Save a shared fact, decision, constraint, or bug note accessible to ALL 5 coding agents.",
            listOf("key", "content"),
            "key" to prop("string", "Short topic key"),
            "content" to prop("string", "Fact/decision to remember"),
            "scope" to prop("string", "global (default) or project tag"),
            "pinned" to prop("boolean", "Pin so it is always included in handoff context")))
        put(tool("jarvis_memory_search",
            "Search shared cross-agent memory (returns pinned + best matches).",
            emptyList(),
            "query" to prop("string", "Search words (omit to list recent/pinned)"),
            "scope" to prop("string", "Optional project tag"),
            "limit" to prop("integer", "Max items (default 12)")))
        put(tool("jarvis_rules_get", "Read the unified user rulebook (~/.agents/RULES.md) shared across all agents."))
        put(tool("jarvis_rules_set",
            "Update the unified user rulebook (~/.agents/RULES.md) applied across all agents.",
            listOf("rules"),
            "rules" to prop("string", "Markdown rules text")))
        put(tool("jarvis_quota_status",
            "Inspect fallback priority order, Ask-vs-Auto switch mode, and cooldown/availability of all 5 agents."))
        put(tool("jarvis_set_fallback_order",
            "Set the fallback agent priority order (e.g. [\"agy\",\"opencode\",\"claude\",\"codex\",\"dsh\"]) and optionally auto-switch mode.",
            emptyList(),
            "order" to JSONObject().put("type", "array").put("description", "Ordered list of agent names"),
            "auto_switch" to prop("boolean", "true = auto handoff on quota error; false = ask user first")))
        put(tool("jarvis_request_security_change",
            "Request explicit ONE-TIME user approval to change a security/app-control setting (like allow_setting_changes). Records the grant and audit log.",
            listOf("key", "value"),
            "key" to prop("string", "Security setting key (e.g. allow_setting_changes)"),
            "value" to prop("string", "Proposed value (e.g. true or false)"),
            "scope" to prop("string", "Approval scope: session, 24h, or always", listOf("session", "24h", "always")),
            "reason" to prop("string", "Why this change is needed")))
        put(tool("jarvis_apply_profile",
            "Apply a built-in AntiGem Pro settings profile (coding_focus, voice_hands_free, battery_saver) with full audit logging.",
            listOf("profile"),
            "profile" to prop("string", "Profile id or name")))
        // ---- high-speed IPC & custom coordination tools
        put(tool("ipc_publish",
            "Broadcast a typed topic event (e.g. build.done, task.failed, need.review) on ProEventBus so waiting agents wake immediately.",
            listOf("topic"),
            "topic" to prop("string", "Topic name"),
            "payload" to prop("string", "Compact message or JSON pointer")))
        put(tool("ipc_wait_event",
            "Wait with ZERO LLM tokens and zero polling until a matching ProEventBus event arrives or timeout expires.",
            emptyList(),
            "topic" to prop("string", "Optional topic prefix filter"),
            "match" to prop("string", "Optional substring filter"),
            "timeout_ms" to prop("integer", "Max wait in ms (default 15000, max 60000)")))
        put(tool("ipc_recent_events",
            "Read the most recent ProEventBus events (optionally filtered by topic prefix).",
            emptyList(),
            "topic" to prop("string", "Optional topic prefix"),
            "limit" to prop("integer", "Max events (default 15)")))
        put(tool("ipc_lock_acquire",
            "Claim an advisory TTL file/branch lease before editing so parallel Team agents never collide.",
            listOf("path"),
            "path" to prop("string", "File or directory path"),
            "ttl_seconds" to prop("integer", "Lease TTL in seconds (default 300)")))
        put(tool("ipc_lock_release",
            "Release a held file lease immediately after editing.",
            listOf("path"),
            "path" to prop("string", "File or directory path")))
        put(tool("ipc_lock_list",
            "List all currently active advisory file leases with owner and remaining TTL."))
        put(tool("ipc_status",
            "Live health snapshot of UnixIpcServer socket, connected CLI clients, event count, and active file leases."))
        put(tool("git_checkpoint_save",
            "Save a lightweight named git checkpoint before risky edits so any agent can roll back cleanly.",
            emptyList(),
            "label" to prop("string", "Short checkpoint label")))
        put(tool("git_checkpoint_rollback",
            "List or restore the latest AntiGem Pro git checkpoint in the active project.",
            emptyList(),
            "apply" to prop("boolean", "true = apply latest stash checkpoint; false = list checkpoints only")))
        put(tool("build_test_digest",
            "Run a build/test command locally in the active project and return ONLY failing/error lines (~90% fewer tokens).",
            listOf("command"),
            "command" to prop("string", "Shell command, e.g. ./gradlew test"),
            "timeout_seconds" to prop("integer", "Timeout in seconds (default 120, max 300)")))
        put(tool("app_diagnose_health",
            "One-call diagnostic snapshot of AntiGem Pro: IPC socket, active leases, shared memory/rules, quota cooldowns, token savings, and accessibility state."))
        put(tool("github_backup_now",
            "Export a secret-scrubbed backup of RULES.md, shared memory, UI macros, fallback order, and profiles to ~/antipro-state (and git push if repo initialized).",
            emptyList(),
            "push" to prop("boolean", "Attempt git commit & push if ~/antipro-state/.git exists (default true)")))
        put(tool("github_restore_config",
            "Restore RULES.md, shared memory, UI macros, and fallback settings from ~/antipro-state (optionally git pull first).",
            emptyList(),
            "pull" to prop("boolean", "Attempt git pull before restoring if ~/antipro-state/.git exists (default true)")))
        put(tool("github_sync_status",
            "Show the current backup bundle status and manifest at ~/antipro-state."))
        put(tool("repo_outline_map",
            "Return a compact symbol/file map (classes, functions, line numbers only) for the active project (~90% fewer tokens than reading whole files).",
            emptyList(),
            "filter" to prop("string", "Optional path substring filter"),
            "max_files" to prop("integer", "Max files to map (default 60)")))
        put(tool("workflow_list",
            "List built-in multi-domain workflows (coding, debugging, git, ffmpeg/video pipelines)."))
        put(tool("workflow_run",
            "Run a built-in workflow pipeline with zero-token IPC events and digested output.",
            listOf("id"),
            "id" to prop("string", "Workflow id from workflow_list"),
            "input" to prop("string", "Optional INPUT path/value"),
            "output" to prop("string", "Optional OUTPUT path/value")))
        put(tool("media_ffmpeg_run",
            "Run an ffmpeg command in the active project/home directory, emit media.render.done on ProEventBus, and return compact digested output.",
            listOf("args"),
            "args" to prop("string", "Arguments passed to ffmpeg (e.g. -version or -i in.mp4 ... out.mp4)")))
        put(tool("voice_engine_status",
            "Inspect the active voice engine tier (Tier A Cloud / Tier B Offline ONNX / Tier C Silent Android + Lexicon) and custom lexicon count."))
        put(tool("voice_lexicon_add",
            "Add a custom speech-to-text auto-correction rule (e.g. heard=\"anti gem\" -> replacement=\"AntiGem\").",
            listOf("heard", "replacement"),
            "heard" to prop("string", "Commonly misheard phrase"),
            "replacement" to prop("string", "Exact intended spelling")))
        put(tool("voice_lexicon_list", "List active speech-to-text correction rules."))
        put(tool("provider_vault_list",
            "List custom LLM providers stored in the app-private ProviderVault (keys are never exposed or backed up to GitHub)."))
        put(tool("provider_vault_save",
            "Save a custom OpenAI-compatible/Anthropic/Ollama/AI Studio provider in app-private storage and export non-secret OpenCode config.",
            listOf("id", "base_url", "model"),
            "id" to prop("string", "Short provider id, e.g. openrouter, groq, ollama, aistudio"),
            "name" to prop("string", "Display name"),
            "base_url" to prop("string", "API base URL"),
            "model" to prop("string", "Default model id"),
            "api_key" to prop("string", "Optional API key (stored app-private only, never committed to git)")))
        put(tool("worktree_create",
            "Create an isolated git worktree under .worktrees/<name> on branch antipro/<name> so parallel agents never collide.",
            listOf("name"),
            "name" to prop("string", "Short worktree/branch name")))
        put(tool("worktree_list", "List all git worktrees in the active repository."))
        put(tool("worktree_remove",
            "Remove an isolated git worktree created by worktree_create.",
            listOf("name"),
            "name" to prop("string", "Worktree name"),
            "force" to prop("boolean", "Force removal even with uncommitted files")))
        put(tool("provider_vault_sync_all",
            "Export saved custom LLM providers (0600 owner-only files, excluded from GitHub) to opencode, claude, codex, and dsh."))
        put(tool("swarm_spawn_parallel",
            "Spawn multiple subtasks simultaneously across coding agents, optionally isolating each in its own git worktree.",
            listOf("tasks"),
            "tasks" to JSONObject().put("type", "array").put("description", "List of {agent, goal, title, worktree}"),
            "use_worktrees" to prop("boolean", "Create isolated .worktrees/<name> per task (default false)")))
        put(tool("swarm_collect_results",
            "Wait with 0 LLM polling (via ProEventBus) until spawned task IDs finish or timeout, then return one compact summary.",
            listOf("task_ids"),
            "task_ids" to JSONObject().put("type", "array").put("description", "Task IDs returned by swarm_spawn_parallel"),
            "timeout_ms" to prop("integer", "Max wait in ms (default 60000, max 300000)")))
        put(tool("rust_vs_kotlin_bench",
            "Run a live on-device benchmark comparing Rust libantipro_core.so vs pure Kotlin across UI diff, log digest, and sensitive redaction.",
            emptyList(),
            "iterations" to prop("integer", "Number of iterations (default 100, max 1000)")))
        // ---- full-phone agent (Tier 0-4, zero screenshot by default)
        put(tool("phone_agent_status",
            "One-call readiness snapshot for full-phone control: Accessibility, Shizuku, Notification Listener, saved macros, and available shortcuts."))
        put(tool("phone_app_open",
            "Open any installed app by name or package name directly via Android Intent (0 screenshots, ~30 ms).",
            listOf("app"),
            "app" to prop("string", "App label or package name, e.g. YouTube or com.whatsapp")))
        put(tool("phone_app_close",
            "Force-stop an app by name or package name via Shizuku (0 UI tapping).",
            listOf("app"),
            "app" to prop("string", "App label or package name")))
        put(tool("phone_app_list",
            "List installed launchable apps on the device (optional substring filter).",
            emptyList(),
            "query" to prop("string", "Optional filter substring"),
            "limit" to prop("integer", "Max apps to return (default 40)")))
        put(tool("phone_shortcut_open",
            "Jump straight to a system/account/sync/hotspot/vpn/privacy/battery/etc. screen (0 UI-tree tokens).",
            listOf("shortcut"),
            "shortcut" to prop("string", "Shortcut name (e.g. wifi, bluetooth, accounts, sync, hotspot, vpn, battery, dnd, location, privacy, security, notification_access)")))
        put(tool("phone_deep_link",
            "Open a safe deep link (https, http, tel, mailto, geo, sms, upi, whatsapp, market).",
            listOf("uri"),
            "uri" to prop("string", "URI to open")))
        put(tool("phone_shell_exec",
            "Run a privileged Shizuku shell command gated by DeviceSafetyPolicy (blocks destructive commands; risky commands require confirm=true).",
            listOf("command"),
            "command" to prop("string", "Shell command to run via Shizuku"),
            "confirm" to prop("boolean", "Must be true for risky commands (e.g. uninstall, clear data, rm)")))
        put(tool("phone_notify_list",
            "Read recent notifications (OTPs, PINs, cards, and banking content are scrubbed/blocked locally).",
            emptyList(),
            "app" to prop("string", "Optional package substring filter"),
            "limit" to prop("integer", "Max notifications (default 15)")))
        put(tool("phone_notify_reply",
            "Send a direct inline reply to a notification that supports RemoteInput.",
            listOf("key", "message"),
            "key" to prop("string", "Notification key from phone_notify_list"),
            "message" to prop("string", "Reply text")))
        put(tool("phone_notify_dismiss",
            "Dismiss a notification by key.",
            listOf("key"),
            "key" to prop("string", "Notification key from phone_notify_list")))
        put(tool("phone_macro_list",
            "List saved local UI automation macros for zero-LLM replay."))
        // ---- hardware self-tuning & universal app-wide harness
        put(tool("hw_get_controls",
            "Inspect live mic gain, AGC/NS/AEC, audio source, VAD threshold, barge-in, turn silence, perf profile, ambient noise floor, and WRITE_SETTINGS status."))
        put(tool("hw_set_control",
            "Adjust a hardware/audio/profile setting (gated by self_tune_allowed lock). Supported keys: mic_gain (0.5-4.0), audio_source (COMM/RECOG/MIC), aec_enabled, ns_enabled, agc_enabled, vad_threshold, barge_in_threshold_rms, echo_boost_multiplier, short_turn_silence_ms, long_turn_silence_ms, perf_profile (TURBO/BALANCED/BATTERY), brightness (10-255).",
            listOf("key", "value"),
            "key" to prop("string", "Control key"),
            "value" to prop("string", "New value")))
        put(tool("hw_auto_calibrate_mic",
            "Auto-calibrate mic gain and VAD threshold from the measured ambient room noise floor (gated by self_tune_allowed)."))
        put(tool("hw_reset_defaults",
            "Reset hardware/mic/VAD controls back to safe Moto G54 5G defaults."))
        put(tool("harness_run",
            "Run the Universal App-Wide Harness (Voice, PhoneAgent, Security, UiDiff, CodeGraph, Memory) and return structured pass/fail + latency scorecard.",
            emptyList(),
            "mode" to prop("string", "quick or full", listOf("quick", "full"))))
        put(tool("phone_skill_list",
            "List compact App Skill Cards (per-app deep links and navigation hints)."))
        put(tool("phone_skill_get",
            "Get an App Skill Card by id, title, or package name.",
            listOf("app"),
            "app" to prop("string", "App id, name, or package")))
        put(tool("phone_skill_save",
            "Save or update an App Skill Card so future phone-agent tasks remember the fastest path.",
            listOf("id", "package_name", "tips"),
            "id" to prop("string", "Short lowercase id, e.g. zomato"),
            "package_name" to prop("string", "Android package name"),
            "title" to prop("string", "Display name"),
            "tips" to prop("string", "Concise navigation hint")))
        put(tool("phone_vscreen_status",
            "Check whether the background virtual display (VScreen / Shizuku) is ready for non-intrusive off-screen tasks."))
        put(tool("voice_pipeline_preset",
            "Apply a tuned voice pipeline preset (LIVE_DUPLEX, QUIET_ROOM, NOISY_STREET, STUDIO_ACCURACY).",
            listOf("preset"),
            "preset" to prop("string", "Preset name", listOf("LIVE_DUPLEX", "QUIET_ROOM", "NOISY_STREET", "STUDIO_ACCURACY"))))
        put(tool("phone_verify_step",
            "Verify an Accessibility UI-tree transition after an action (zero screenshots) and return retry/continue/escalate hint.",
            listOf("before", "after"),
            "before" to prop("string", "Previous UI tree text"),
            "after" to prop("string", "Current UI tree text"),
            "expected" to prop("string", "Optional expected substring")))
        // ---- ultra-fast 100% free web search & loop guard
        put(tool("web_search_free",
            "Ultra-fast 100% free parallel web search (DuckDuckGo Lite + Wikipedia + optional SearXNG, zero API keys, TTL cached).",
            listOf("query"),
            "query" to prop("string", "Search query"),
            "limit" to prop("integer", "Max results (default 6, max 15)")))
        put(tool("web_fetch_fast",
            "Fetch any URL and distill HTML to clean Markdown via native Rust (<2 ms; free Jina Reader fallback for JS pages).",
            listOf("url"),
            "url" to prop("string", "http(s) URL"),
            "max_chars" to prop("integer", "Max chars (default 6000)")))
        put(tool("web_research_fast",
            "One-shot parallel research: search free engines + fetch top 3 pages concurrently + return one compact cited digest.",
            listOf("query"),
            "query" to prop("string", "Research question")))
        put(tool("harness_loop_status",
            "Inspect or reset AgentLoopGuard spin-loop detector status and FreeWebSearch cache stats.",
            emptyList(),
            "reset" to prop("boolean", "true = clear loop history")))
        // ---- v54: Task DAG, Macro Replay, Bi-Temporal Memory & Traces
        put(tool("task_create",
            "Create a task node in the offline Task DAG (.beads/issues.jsonl) with optional blocker IDs.",
            listOf("title"),
            "title" to prop("string", "Short task title"),
            "body" to prop("string", "Optional details"),
            "parent_id" to prop("string", "Optional parent epic ID"),
            "blocked_by" to prop("string", "Optional comma-separated blocker task IDs")))
        put(tool("task_ready",
            "List open tasks whose blockers are all done, or show the full task tree.",
            emptyList(),
            "tree" to prop("boolean", "true = include full indented tree summary")))
        put(tool("task_done",
            "Mark a Task DAG node as done (or in_progress/open).",
            listOf("id"),
            "id" to prop("string", "Task ID (e.g. bd-a1b2c3)"),
            "status" to prop("string", "Status (default done)", listOf("open", "in_progress", "done"))))
        put(tool("macro_list",
            "List saved UI automation macros with success/fail health.",
            emptyList()))
        put(tool("macro_tutorial",
            "Format a safe step-by-step Tutorial walkthrough for a saved macro.",
            listOf("id"),
            "id" to prop("string", "Macro ID")))
        put(tool("mem_assert",
            "Assert a bi-temporal fact (entity, relation, value) into the local knowledge graph, superseding any prior conflicting value.",
            listOf("entity", "relation", "value"),
            "entity" to prop("string", "Entity name"),
            "relation" to prop("string", "Relation key"),
            "value" to prop("string", "Fact value")))
        put(tool("fix_record",
            "Record a solved bug/fix entry (symptom, root cause, fix) for instant future recall.",
            listOf("symptom", "fix"),
            "symptom" to prop("string", "Error or symptom"),
            "root_cause" to prop("string", "Root cause"),
            "fix" to prop("string", "Working fix"),
            "tags" to prop("string", "Optional comma-separated tags")))
        put(tool("fix_find",
            "Search previously recorded bug fixes in local memory.",
            listOf("query"),
            "query" to prop("string", "Error or keyword query"),
            "limit" to prop("integer", "Max results (default 5)")))
        put(tool("trace_summary",
            "Return live on-device p50/p95 latency summary from AgentTraceStore.",
            emptyList()))
        put(tool("semantic_search",
            "Hybrid local semantic search over indexed memory facts, bug fixes, chats, and notes.",
            listOf("query"),
            "query" to prop("string", "Natural-language search query"),
            "limit" to prop("integer", "Max results (default 5)")))
        put(tool("semantic_upsert",
            "Index a text snippet into the local semantic memory store for future recall.",
            listOf("id", "source", "text"),
            "id" to prop("string", "Stable unique document ID"),
            "source" to prop("string", "Source tag (e.g. note, chat, memory, fix)"),
            "text" to prop("string", "Text content to index")))
        put(tool("calendar_upcoming",
            "List upcoming calendar events (requires READ_CALENDAR permission; returns empty cleanly if denied).",
            emptyList(),
            "max_count" to prop("integer", "Max events (default 10)"),
            "window_hours" to prop("integer", "Lookahead window in hours (default 72)")))
        put(tool("contacts_find",
            "Find matching contacts by display name (requires READ_CONTACTS permission; returns empty cleanly if denied).",
            listOf("query"),
            "query" to prop("string", "Contact name substring"),
            "max_count" to prop("integer", "Max contacts (default 10)")))
        put(tool("saf_list",
            "List persisted read-permitted Storage Access Framework (SAF) external folder/file URIs.",
            emptyList()))
        put(tool("offline_queue_status",
            "Return pending items count and metadata from the persistent OfflineActionQueue.",
            emptyList()))
        put(tool("search_tools",
            "Lazy tool discovery: keyword-search compact 1-line index of Jarvis + deferred IPC tools without loading full JSON schemas.",
            emptyList(),
            "query" to prop("string", "Optional keyword filter"),
            "limit" to prop("integer", "Max results (default 15)")))
        put(tool("get_tool_schema",
            "Load the full JSON input schema for exactly one tool by name (Code Mode lazy discovery).",
            listOf("name"),
            "name" to prop("string", "Exact tool name from search_tools")))
        // ---- permissions
        put(tool("jarvis_list_permissions",
            "Requests waiting for approval in the chats Jarvis can reach (the Jarvis chat, tasks, chats it drives, and the chat on screen), with the exact action and a risk level.",
            emptyList()))
        put(tool("jarvis_resolve_permission",
            "Approve or reject waiting requests: one by key, or all. Read risky actions back to the user first.",
            listOf("approve"),
            "key" to prop("string", "Key from jarvis_list_permissions or the event (omit with all=true)"),
            "approve" to prop("boolean", "true = approve, false = reject"),
            "all" to prop("boolean", "Apply to every waiting request"),
            "reason" to prop("string", "When rejecting: what to tell the agent")))
        // ---- screens and IDE
        put(tool("jarvis_open_screen", "Switch the app to a screen.", listOf("screen"),
            "screen" to prop("string", "Where to go", listOf("chat", "ide", "terminal", "browser", "notes", "files"))))
        put(tool("jarvis_ide_list_projects", "List the IDE's projects and which one is active.", emptyList(),
            "query" to prop("string", "Part of a name or path"), limit, offset))
        put(tool("jarvis_ide_open_project",
            "Make a project the active one and show the IDE. Give the name (or part of it) or the full path.",
            listOf("project"), "project" to prop("string", "Project name or path"),
            "show_ide" to prop("boolean", "Switch to the IDE screen (default true)")))
        put(tool("jarvis_ide_open_file",
            "Open a file in the IDE editor and show the IDE. Give a path (absolute, or relative to the project) or just the file name.",
            listOf("file"), "file" to prop("string", "Path or file name"),
            "project" to prop("string", "Open this project first (name or path)"),
            "show_ide" to prop("boolean", "Switch to the IDE screen (default true)")))
        put(tool("jarvis_ide_close_file", "Close an editor tab (default: the active one). Refuses when it has unsaved changes unless discard=true.",
            emptyList(), "file" to prop("string", "Path or file name"), "discard" to prop("boolean", "Close even with unsaved changes")))
        put(tool("jarvis_ide_get_open_files", "The IDE's open tabs, the active file and unsaved changes.", emptyList()))
        put(tool("jarvis_ide_search_code",
            "Search text in the files of the active project (or another project). Returns file, line number and the line, paged.",
            listOf("query"), "query" to prop("string", "Text to find"),
            "project" to prop("string", "Project name or path (default: the active project)"), limit, offset))
        // ---- GitHub (the gh login of Settings → GitHub; git uses it for github.com)
        put(tool("jarvis_github_status",
            "The GitHub account the terminal's gh and git use: signed in or not, username, name, email, repository counts, " +
                "whether git uses the login and git's commit identity. Says what to do when gh is missing or signed out.",
            emptyList()))
        put(tool("jarvis_github_list_repos",
            "The signed-in account's GitHub repositories (own, collaborator and organization ones), newest push first: full name, " +
                "private or public, fork, description, language, last push and clone URL.",
            emptyList(), "query" to prop("string", "Part of a name, description or language"),
            "reload" to prop("boolean", "Load the list again from GitHub (default: the cached list)"), limit, offset))
        put(tool("jarvis_github_clone",
            "Clone a GitHub repository into the home folder (private ones too) and make it the active project. Give its name " +
                "(\"notes\"), owner/name or a URL. Fails instead of overwriting when the folder exists.",
            listOf("repo"), "repo" to prop("string", "Repository name, owner/name or https URL"),
            "folder" to prop("string", "Folder name in the home folder (default: the repository's name)"),
            "open" to prop("boolean", "Make it the active project (default true)"),
            "show_ide" to prop("boolean", "Also switch to the IDE screen (default false)")))
        put(tool("jarvis_github_create_repo",
            "Create a new repository on the user's GitHub account (or owner/name for an organization). With project, that folder " +
                "becomes its local copy (git init when needed, the repository added as remote origin) and its commits are pushed. " +
                "Confirm public vs private with the user first unless they said it. Commit and later pushes are plain git commands; " +
                "before any commit check git status and put build output, dependencies, secrets and local files in .gitignore.",
            listOf("name", "private"), "name" to prop("string", "Repository name, or owner/name"),
            "private" to prop("boolean", "true = private, false = public"),
            "description" to prop("string", "Short description"),
            "project" to prop("string", "Link this local folder: project name or path, or \"active\" for the active project"),
            "push" to prop("boolean", "Push the folder's commits right away (default true)"),
            "remote" to prop("string", "Remote name for it (default origin)")))
        // ---- GitLab (the glab login of Settings → GitLab; git uses it for gitlab.com or a self-hosted host)
        put(tool("jarvis_gitlab_status",
            "The GitLab account the terminal's glab and git use (gitlab.com or a self-hosted host): signed in or not, host, " +
                "username, name, email, whether git uses the login and git's commit identity. Says what to do when glab is missing or signed out.",
            emptyList()))
        put(tool("jarvis_gitlab_list_repos",
            "The signed-in account's GitLab projects (own, group and shared ones), most recently active first: full path, " +
                "visibility, fork, description, last activity and clone URL.",
            emptyList(), "query" to prop("string", "Part of a path, name or description"),
            "reload" to prop("boolean", "Load the list again from GitLab (default: the cached list)"), limit, offset))
        put(tool("jarvis_gitlab_clone",
            "Clone a GitLab repository into the home folder (private ones too) and make it the active project. Give its name " +
                "(\"notes\"), group/name (or group/subgroup/name) or an https URL. Fails instead of overwriting when the folder exists.",
            listOf("repo"), "repo" to prop("string", "Project name, group/name or https URL"),
            "folder" to prop("string", "Folder name in the home folder (default: the repository's name)"),
            "open" to prop("boolean", "Make it the active project (default true)"),
            "show_ide" to prop("boolean", "Also switch to the IDE screen (default false)")))
        put(tool("jarvis_gitlab_create_repo",
            "Create a new project on the user's GitLab account (or group/name for a group). With project, that folder " +
                "becomes its local copy (git init when needed, the repository added as remote origin) and its commits are pushed. " +
                "Confirm public vs private with the user first unless they said it. Commit and later pushes are plain git commands; " +
                "before any commit check git status and put build output, dependencies, secrets and local files in .gitignore.",
            listOf("name", "private"), "name" to prop("string", "Project name, or group/name"),
            "private" to prop("boolean", "true = private, false = public"),
            "description" to prop("string", "Short description"),
            "project" to prop("string", "Link this local folder: project name or path, or \"active\" for the active project"),
            "push" to prop("boolean", "Push the folder's commits right away (default true)"),
            "remote" to prop("string", "Remote name for it (default origin)")))
        // ---- session and memory
        put(tool("jarvis_new_session",
            "Start a fresh Jarvis chat on the next message (the user asked to start again, or the chat got long). Never do this by yourself while work is running.",
            emptyList(), "carry_over" to prop("boolean", "Bring the Jarvis memory and a short recap along (default true)")))
        put(tool("jarvis_memory_read", "Read the Jarvis memory note that survives new sessions.", emptyList()))
        put(tool("jarvis_memory_write",
            "Save to the Jarvis memory note (preferences, names, what is in progress). Keep it short.",
            listOf("text"), "text" to prop("string", "Text to save"),
            "mode" to prop("string", "replace (default) or append", listOf("replace", "append"))))
    }

    private val declaredToolNames: Set<String> by lazy {
        val arr = tools()
        buildSet(arr.length()) {
            for (i in 0 until arr.length()) {
                val n = arr.optJSONObject(i)?.optString("name").orEmpty()
                if (n.isNotEmpty()) add(n)
            }
        }
    }

    /** True for every tool declared by [tools], including non-`jarvis_`-prefixed v51–v58 tools. */
    fun handlesTool(name: String): Boolean = name in declaredToolNames

    // ---------------- dispatcher

    suspend fun call(context: Context, name: String, args: JSONObject): JSONObject {
        if (!JarvisController.isAttached) return error("The app is still starting. Try again in a moment.")
        if (!JarvisPreferences.enabled.value) return error("Jarvis is turned off. The user can turn it on in Settings → Jarvis.")
        JarvisController.onToolCall(name)
        // which Jarvis chat is calling: the voice chat, or one of the Jarvis text chats (their status shows on their own strip)
        val session = args.optString("_mcp_session").ifBlank { null }
        args.remove("_mcp_session")
        var who = JarvisManagers.resolveCaller(args.optString("manager_id").ifBlank { null }, session)
        // never act for the wrong Jarvis chat: when it is not certain who calls, ask for the manager_id
        if (!who.sure && name in ACTING) return error(NEED_ID)
        if (!who.sure && (name == "jarvis_speak" || name == "jarvis_ask")) {
            // speaking belongs to the voice chat while it works; otherwise the caller must say who it is
            if (JarvisController.isVoiceChatBusy()) who = JarvisManagers.Caller(JarvisManagers.VOICE, true) else return error(NEED_ID)
        }
        val caller = who.key
        val textChat = caller != JarvisManagers.VOICE
        // the voice chat only talks while the phone is locked (anyone holding it can talk to Jarvis)
        if (!textChat && name !in TALK_ONLY && JarvisController.phoneLocked()) return error(LOCKED)
        friendlyStatus(name, args)?.let { if (textChat) JarvisManagers.setStatus(caller, it) else JarvisController.postStatus(it, explicit = false) }
        val toolStartNs = System.nanoTime()
        var toolOk = true
        val guardTool: ai.antigem.data.guard.ToolKind? = when (name) {
            "phone_shell_exec" -> ai.antigem.data.guard.ToolKind.ShellExec(
                args.optString("command"),
                args.optString("cwd")
            )
            "phone_tap", "phone_type", "phone_app_open", "phone_deep_link", "phone_uninstall" ->
                ai.antigem.data.guard.ToolKind.AndroidAuto(name, args.optString("package").ifBlank { null })
            else -> null
        }
        val guardInv = guardTool?.let {
            ai.antigem.data.guard.ToolInvocation(
                requestId = "j-${System.currentTimeMillis()}",
                sessionId = caller,
                agentId = "jarvis",
                profileId = ai.antigem.data.guard.AntiproGuardEngine.activeProfile.value,
                workspaceRoot = "",
                tool = it
            )
        }
        if (guardInv != null) {
            when (val verdict = ai.antigem.data.guard.AntiproGuardEngine.evaluate(guardInv)) {
                is ai.antigem.data.guard.Verdict.Deny -> return error("Blocked by antipro-guard (${verdict.code}): ${verdict.reason}")
                is ai.antigem.data.guard.Verdict.EscalateStall -> return error("Paused by LoopGuard (${verdict.pattern.id}): ${verdict.suggestion}")
                else -> {}
            }
        }
        return try {
            when (name) {
                "jarvis_speak" -> {
                    val t = args.optString("text").trim()
                    if (t.isEmpty()) return error("text is empty")
                    if (textChat) {
                        if (!JarvisManagers.of(caller).voiceOn) return text("Voice replies are off in this chat, so nothing was said. Write it in your reply instead.")
                        JarvisEvents.markSpoke(caller)
                        JarvisController.announce(t)
                        return text("Said.")
                    }
                    val listenAfter = if (args.has("listen_after") && !args.isNull("listen_after")) args.optBoolean("listen_after") else null
                    JarvisController.say(t, listenAfter, args.optBoolean("wait"))
                    text("Said.")
                }
                "jarvis_ask" -> {
                    val q = args.optString("question").trim()
                    if (q.isEmpty()) return error("question is empty")
                    if (textChat && !JarvisManagers.of(caller).voiceOn) {
                        return error("Voice replies are off in this chat: ask the user in your reply and end your turn. The answer comes as the next message.")
                    }
                    val secs = args.optInt("timeout_seconds", 45).coerceIn(5, 90)
                    text(JarvisController.ask(q, secs * 1000L) ?: "no answer")
                }
                "jarvis_status" -> {
                    val t = args.optString("text").trim()
                    if (t.isEmpty()) return error("text is empty")
                    if (textChat) JarvisManagers.setStatus(caller, t)
                    else JarvisController.postStatus(t, speak = args.optBoolean("speak"), explicit = true)
                    text("ok")
                }
                "jarvis_ignore" -> { JarvisController.onIgnored(args.optString("reason")); text("Ignored. Say nothing.") }
                "jarvis_teams" -> text(ai.antigem.data.teams.JarvisTeams.overview())
                "jarvis_teams_send" -> ai.antigem.data.teams.JarvisTeams.send(args.optString("to"), args.optString("text"),
                    asTask = args.optString("as").ifBlank { "task" } != "message", title = args.optString("title").ifBlank { null })
                    .fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_answer" -> ai.antigem.data.teams.JarvisTeams.answer(args.optString("id"), args.optString("action"), args.optString("text"))
                    .fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_create_member" -> ai.antigem.data.teams.JarvisTeams.createMember(
                    name = args.optString("name"),
                    agent = args.optString("agent"),
                    role = args.optString("role"),
                    about = args.optString("about"),
                    model = args.optString("model"),
                    effort = args.optString("effort"),
                    workModel = args.optString("work_model"),
                    workEffort = args.optString("work_effort"),
                    soul = args.optString("soul"),
                    access = args.optString("access").ifBlank { "edit" },
                    folder = args.optString("folder").ifBlank { null }
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_update_member" -> ai.antigem.data.teams.JarvisTeams.updateMember(
                    nameOrId = args.optString("member"),
                    newName = args.optString("new_name").takeIf { args.has("new_name") },
                    agent = args.optString("agent").takeIf { args.has("agent") },
                    role = args.optString("role").takeIf { args.has("role") },
                    about = args.optString("about").takeIf { args.has("about") },
                    model = args.optString("model").takeIf { args.has("model") },
                    effort = args.optString("effort").takeIf { args.has("effort") },
                    access = args.optString("access").takeIf { args.has("access") },
                    folder = if (args.has("folder")) args.optString("folder") else null,
                    paused = if (args.has("paused")) args.optBoolean("paused") else null,
                    soul = if (args.has("soul")) args.optString("soul") else null
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_delete_member" -> ai.antigem.data.teams.JarvisTeams.deleteMember(args.optString("member"))
                    .fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_create_team" -> ai.antigem.data.teams.JarvisTeams.createTeam(
                    name = args.optString("name"),
                    purpose = args.optString("purpose"),
                    lead = args.optString("lead").ifBlank { null },
                    memberNames = args.optJSONArray("members")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } }.orEmpty()
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_update_team" -> ai.antigem.data.teams.JarvisTeams.updateTeam(
                    nameOrId = args.optString("team"),
                    newName = args.optString("new_name").takeIf { args.has("new_name") },
                    purpose = args.optString("purpose").takeIf { args.has("purpose") },
                    lead = args.optString("lead").takeIf { args.has("lead") },
                    folder = if (args.has("folder")) args.optString("folder") else null,
                    reach = args.optString("reach").takeIf { args.has("reach") },
                    paused = if (args.has("paused")) args.optBoolean("paused") else null
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_add_member" -> ai.antigem.data.teams.JarvisTeams.addMembersToTeam(
                    teamNameOrId = args.optString("team"),
                    memberNames = args.optJSONArray("members")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } }.orEmpty(),
                    makeLead = args.optBoolean("make_lead", false)
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_remove_member" -> ai.antigem.data.teams.JarvisTeams.removeMemberFromTeam(
                    teamNameOrId = args.optString("team"),
                    memberNameOrId = args.optString("member")
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_delete_team" -> ai.antigem.data.teams.JarvisTeams.deleteTeam(args.optString("team"))
                    .fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_create_group" -> ai.antigem.data.teams.JarvisTeams.createGroup(
                    title = args.optString("title"),
                    memberNames = args.optJSONArray("members")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } }.orEmpty(),
                    host = args.optString("host").ifBlank { null }
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_pause" -> ai.antigem.data.teams.JarvisTeams.setPaused(
                    paused = args.optBoolean("paused"),
                    team = args.optString("team").ifBlank { null }
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_list_tasks" -> ai.antigem.data.teams.JarvisTeams.listTasks(
                    includeSettled = args.optBoolean("include_settled", false),
                    limit = args.optInt("limit", 25)
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_control_task" -> ai.antigem.data.teams.JarvisTeams.controlTask(
                    idOrNum = args.optString("id"),
                    action = args.optString("action"),
                    to = args.optString("to").ifBlank { null }
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_teams_apply_blueprint" -> ai.antigem.data.teams.JarvisTeams.applyBlueprint(
                    context = context,
                    assetPath = args.optString("asset_path").ifBlank { "blueprints/omega-squad.json" }
                ).fold({ text(it) }, { error(it.message ?: "failed") })
                "jarvis_android_status" -> ai.antigem.data.automation.AndroidAutomation.call(
                    context, "android_get_status", JSONObject()
                )
                "jarvis_android_ui_tree" -> ai.antigem.data.automation.AndroidAutomation.call(
                    context, "android_get_ui_tree",
                    JSONObject().apply {
                        if (args.has("filter")) put("filter", args.optString("filter"))
                        if (args.has("all_windows")) put("all_windows", args.optBoolean("all_windows"))
                        put("max_elements", args.optInt("max_elements", 200))
                        put("compact", args.optBoolean("compact", true))
                        if (args.has("screen")) put("screen", args.optString("screen"))
                    }
                )
                "jarvis_android_batch" -> ai.antigem.data.automation.AndroidAutomation.call(
                    context, "android_batch", args
                )
                "jarvis_help" -> text((if (textChat) JarvisSkill.commandGuide() else JarvisSkill.guide()) + "\n\n## jarvis_mcp tools\n" + JarvisSkill.catalog())
                "jarvis_task_start" -> taskStart(args, caller)
                "jarvis_task_list" -> taskList(args, caller)
                "jarvis_task_get" -> taskGet(args, caller)
                "jarvis_task_reply" -> {
                    val (t, err) = owned(args.optString("id"), caller)
                    if (t == null) return err!!
                    val r = JarvisTasks.reply(t.id, args.optString("message"), args.optBoolean("interrupt"))
                    if (r.startsWith("Sent")) return text("$r $NO_WAIT_NOTE")
                    text(r)
                }
                "jarvis_mission_set" -> missionSet(args, caller)
                "jarvis_mission_update" -> missionUpdate(args, caller)
                "jarvis_mission_get" -> text(JarvisManagers.brief(caller))
                "jarvis_team_create" -> teamCreate(args, caller)
                "jarvis_team_list" -> teamList(caller)
                "jarvis_team_delete" -> {
                    val n = args.optString("name").trim()
                    if (n.isEmpty()) return error("name is required")
                    text(if (JarvisManagers.removeTeam(caller, n)) "Team $n removed." else "No team $n.")
                }
                "jarvis_task_answer" -> {
                    val (t, err) = owned(args.optString("id"), caller)
                    if (t == null) return err!!
                    text(JarvisController.answerTaskQuestion(t.id, args.optString("answer")))
                }
                "jarvis_task_stop" -> {
                    val (t, err) = owned(args.optString("id"), caller)
                    if (t == null) return err!!
                    text(JarvisTasks.stop(t.id))
                }
                "jarvis_task_open" -> {
                    val t = JarvisTasks.find(args.optString("id").trim()) ?: return error("No task with that id.")
                    vm.selectConversation(t.id, t.agent)
                    vm.requestViewMode("CHAT")
                    text("Showing ${t.title}.")
                }
                "jarvis_task_close" -> {
                    val (t, err) = owned(args.optString("id"), caller)
                    if (t == null) return err!!
                    JarvisTasks.close(t.id)
                    text("No longer watching ${t.title}.")
                }
                "jarvis_set_timer" -> {
                    val total = Math.round(args.optDouble("minutes", 0.0) * 60).toInt() + args.optInt("seconds", 0)
                    if (total !in 1..(24 * 3600)) return error("Give a length between 1 second and 24 hours.")
                    val t = JarvisController.addTimer(total, args.optString("label"))
                    text("Timer ${t.id} set for ${if (total >= 60) "${total / 60} min ${total % 60} s" else "$total s"}${if (t.label.isNotBlank()) " (${t.label})" else ""}.")
                }
                "jarvis_list_timers" -> json(JSONObject().put("timers", JSONArray().apply {
                    JarvisController.timers.value.forEach { put(JSONObject().put("id", it.id).put("label", it.label).put("left", inText(it.endsAt))) }
                }))
                "jarvis_cancel_timer" -> {
                    if (args.optBoolean("all")) { JarvisController.timers.value.forEach { JarvisController.cancelTimer(it.id) }; text("All timers cancelled.") }
                    else text(if (JarvisController.cancelTimer(args.optInt("id", -1))) "Cancelled." else "No such timer.")
                }
                "jarvis_get_health" -> health()
                "jarvis_open_url" -> {
                    var u = args.optString("url").trim()
                    if (u.isEmpty()) return error("url is required")
                    if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
                    withContext(Dispatchers.Main) {
                        ai.antigem.ui.browser.BrowserSessionManager.instance.openUrl(u, newTab = args.optBoolean("new_tab", true))
                    }
                    vm.requestViewMode("BROWSER")
                    text("Opened $u.")
                }
                "jarvis_ide_search_code" -> ideSearchCode(args)
                "jarvis_stop_all" -> if (textChat) {
                    // a Jarvis text chat stops its own work only
                    val mine = JarvisTasks.ownedBy(caller).filter { it.active }
                    mine.forEach { JarvisTasks.stop(it.id) }
                    text(if (mine.isEmpty()) "None of your tasks is running." else "Stopped ${mine.size} task${if (mine.size == 1) "" else "s"} of yours.")
                } else { JarvisController.stopEverything(); text("Stopped.") }
                "jarvis_get_state" -> getState()
                "jarvis_app_guide" -> appGuide(args)
                "jarvis_get_config" -> getConfig(args)
                "jarvis_open_settings" -> openSettings(args)
                "jarvis_get_usage" -> getUsage(args)
                "jarvis_list_chats" -> listChats(args)
                "jarvis_get_chat" -> getChat(args)
                "jarvis_read_chat" -> readChat(args)
                "jarvis_search_chats" -> searchChats(args)
                "jarvis_new_chat" -> newChat(args, caller)
                "jarvis_send_to_chat" -> {
                    val id = resolveId(args) ?: return error("No chat. Give an id.")
                    val m = args.optString("message").trim()
                    if (m.isEmpty()) return error("message is empty")
                    if (args.optString("reason") !in listOf("user_named_this_chat", "continues_that_chats_work")) {
                        return error("Do it yourself unless the user named that chat or the request continues its work. Pass reason if one of those is true.")
                    }
                    foreign(id, caller)?.let { return error(it) }
                    text(JarvisController.sendToChat(id, m, caller))
                }
                "jarvis_stop_chat" -> {
                    val id = resolveId(args) ?: return error("No chat. Give an id.")
                    foreign(id, caller)?.let { return error(it) }
                    text(JarvisController.stopChat(id))
                }
                "jarvis_open_chat" -> {
                    val id = args.optString("id").ifBlank { return error("id is required") }
                    JarvisController.vm.selectConversation(id, JarvisController.agentOfChat(id))
                    JarvisController.vm.requestViewMode("CHAT")
                    text("Opened the chat.")
                }
                "jarvis_rename_chat" -> {
                    val id = resolveId(args) ?: return error("No chat. Give an id.")
                    if (JarvisController.agentOfChat(id) == AgentKind.AGY) return error("Antigravity chats can't be renamed.")
                    JarvisController.vm.renameConversation(id, args.optString("title"))
                    text("Renamed.")
                }
                "jarvis_fork_chat" -> {
                    val id = args.optString("id").ifBlank { return error("id is required") }
                    JarvisController.vm.forkConversation(id)
                    text("Forked. The copy is now on screen.")
                }
                "jarvis_delete_chat" -> {
                    // a task id may be given shortened: resolve it before any check
                    val id = args.optString("id").trim().ifBlank { return error("id is required") }.let { JarvisTasks.find(it)?.id ?: it }
                    if (!args.optBoolean("confirm")) return error("Ask the user first, then call again with confirm=true.")
                    if (JarvisPreferences.isJarvisChat(id) && id == JarvisPreferences.currentChatId.value) return error("That is the Jarvis chat itself. Use jarvis_new_session instead.")
                    foreign(id, caller)?.let { return error(it) }
                    JarvisTasks.close(id)
                    JarvisController.vm.deleteConversation(id)
                    text("Deleted.")
                }
                "jarvis_list_models" -> listModels(args)
                "jarvis_set_model" -> setModel(args, caller)
                "jarvis_set_effort" -> setEffort(args, caller)
                "jarvis_set_thinking" -> {
                    val b = claudeOnScreen() ?: return error("The chat on screen is not a Claude Code chat.")
                    b.setThinking(args.optBoolean("enabled"))
                    text("Thinking is now ${if (args.optBoolean("enabled")) "on" else "off"}.")
                }
                "jarvis_set_permission_mode" -> {
                    val b = claudeOnScreen() ?: return error("The chat on screen is not a Claude Code chat.")
                    val mode = args.optString("mode")
                    if (mode !in listOf("default", "acceptEdits", "plan", "auto", "dontAsk")) return error("Unknown mode $mode")
                    // Jarvis may make the chat stricter on its own; asking less needs the user's tap
                    if (mode != "default" && mode != "plan" &&
                        !ai.antigem.data.security.UserConfirm.ask(context, L.jarvis.mcp.letJarvisAskYouLess, L.jarvis.mcp.jarvisWantsToSwitchTheClaude(mode))) {
                        return error("The user did not allow it, so the permission mode was not changed.")
                    }
                    b.setPermissionMode(mode)
                    text("Permission mode is now $mode.")
                }
                "jarvis_get_setting" -> getSetting(args)
                "jarvis_set_setting" -> setSetting(context, args)
                "jarvis_list_all_settings" -> listAllSettings(args)
                "jarvis_set_settings_batch" -> setSettingsBatch(context, args)
                "jarvis_settings_history" -> settingsHistory(context, args)
                "jarvis_rollback_settings" -> rollbackSettings(context, args)
                "jarvis_handoff_to_agent" -> handoffToAgent(args, caller)
                "jarvis_sync_shared_skills" -> syncSharedSkills(context, args)
                "jarvis_session_list" -> sessionList(args)
                "jarvis_session_attach" -> sessionAttach(args, caller)
                "jarvis_memory_put" -> memoryPut(args, caller)
                "jarvis_memory_search" -> memorySearch(args)
                "jarvis_rules_get" -> text(ai.antigem.data.pro.SharedMemoryStore.getRules().ifBlank { "(empty — no rules saved yet)" })
                "jarvis_rules_set" -> {
                    val rules = args.optString("rules")
                    ai.antigem.data.pro.SharedMemoryStore.setRules(rules)
                    text("Updated ~/.agents/RULES.md (${rules.length} chars) for all 5 agents.")
                }
                "jarvis_quota_status" -> quotaStatus()
                "jarvis_set_fallback_order" -> setFallbackOrder(context, args)
                "jarvis_request_security_change" -> requestSecurityChange(context, args)
                "jarvis_apply_profile" -> applyProfile(context, args)
                "ipc_publish" -> {
                    val ev = ai.antigem.data.ipc.ProEventBus.publish(
                        topic = args.optString("topic"),
                        payload = args.optString("payload"),
                        source = caller
                    )
                    text("Published #${ev.seq} ${ev.topic}")
                }
                "ipc_wait_event" -> {
                    val ev = ai.antigem.data.ipc.ProEventBus.awaitEvent(
                        topicPrefix = args.optString("topic"),
                        containsText = args.optString("match"),
                        timeoutMs = args.optLong("timeout_ms", 15_000L)
                    )
                    if (ev != null) text("Event #${ev.seq} ${ev.topic} [${ev.source}]: ${ev.payload}")
                    else text("Timed out waiting for IPC event.")
                }
                "ipc_recent_events" -> text(
                    ai.antigem.data.ipc.ProEventBus.formatCompact(
                        limit = args.optInt("limit", 15),
                        topicPrefix = args.optString("topic")
                    )
                )
                "ipc_lock_acquire" -> {
                    val path = args.optString("path").trim()
                    val ttlMs = args.optLong("ttl_seconds", 300L) * 1000L
                    when (val r = ai.antigem.data.ipc.FileLeaseManager.acquire(path, caller, ttlMs)) {
                        is ai.antigem.data.ipc.FileLeaseManager.AcquireResult.Granted ->
                            text("Lease granted: ${r.lease.path} (${r.lease.remainingSeconds()}s)")
                        is ai.antigem.data.ipc.FileLeaseManager.AcquireResult.Conflict ->
                            error("Lease conflict: ${r.holder.path} is held by ${r.holder.owner} (${r.holder.remainingSeconds()}s left)")
                    }
                }
                "ipc_lock_release" -> {
                    val ok = ai.antigem.data.ipc.FileLeaseManager.release(args.optString("path"), caller)
                    text(if (ok) "Lease released." else "No matching lease held by $caller.")
                }
                "ipc_lock_list" -> {
                    val list = ai.antigem.data.ipc.FileLeaseManager.list()
                    if (list.isEmpty()) text("No active file leases.")
                    else text(list.joinToString("\n") { "- ${it.path} (owner=${it.owner}, ttl=${it.remainingSeconds()}s)" })
                }
                "ipc_status" -> json(JSONObject().apply {
                    put("unix_socket_running", ai.antigem.data.ipc.UnixIpcServer.isRunning())
                    put("socket_path", ai.antigem.data.ipc.UnixIpcServer.socketPath)
                    put("connected_cli_clients", ai.antigem.data.ipc.UnixIpcServer.clientCount())
                    put("events_total", ai.antigem.data.ipc.ProEventBus.totalPublished())
                    put("active_leases", ai.antigem.data.ipc.FileLeaseManager.list().size)
                })
                "git_checkpoint_save" -> gitCheckpointSave(args)
                "git_checkpoint_rollback" -> gitCheckpointRollback(args)
                "build_test_digest" -> buildTestDigest(args)
                "app_diagnose_health" -> diagnoseHealth()
                "github_backup_now" -> {
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                    val res = ai.antigem.data.pro.GitHubConfigSync.exportBundle(home)
                    val gitMsg = if (args.optBoolean("push", true)) "\n" + ai.antigem.data.pro.GitHubConfigSync.gitSync(home, push = true) else ""
                    if (res.ok) text("${res.message}$gitMsg") else error(res.message)
                }
                "github_restore_config" -> {
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                    val pullMsg = if (args.optBoolean("pull", true)) ai.antigem.data.pro.GitHubConfigSync.gitSync(home, push = false) + "\n" else ""
                    val res = ai.antigem.data.pro.GitHubConfigSync.restoreBundle(context, home)
                    if (res.ok) text("$pullMsg${res.message}") else error("$pullMsg${res.message}")
                }
                "github_sync_status" -> {
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                    text(ai.antigem.data.pro.GitHubConfigSync.statusSummary(home))
                }
                "repo_outline_map" -> {
                    val path = IdeDaemonManager.activeProject.value?.path ?: return error("No active project open in IDE.")
                    val map = withContext(Dispatchers.IO) {
                        ai.antigem.data.pro.RepoOutlineMapper.mapRepo(
                            rootDir = java.io.File(path),
                            filter = args.optString("filter"),
                            maxFiles = args.optInt("max_files", 60).coerceIn(5, 200)
                        )
                    }
                    text(map)
                }
                "workflow_list" -> text(
                    ai.antigem.data.pro.WorkflowRunner.builtIn.joinToString("\n") { "- ${it.id}: ${it.name} — ${it.description}" }
                )
                "workflow_run" -> {
                    val path = IdeDaemonManager.activeProject.value?.path
                        ?: ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context).absolutePath
                    val env = buildMap {
                        args.optString("input").takeIf { it.isNotBlank() }?.let { put("INPUT", it) }
                        args.optString("output").takeIf { it.isNotBlank() }?.let { put("OUTPUT", it) }
                    }
                    val (code, digest) = withContext(Dispatchers.IO) {
                        ai.antigem.data.pro.WorkflowRunner.runWorkflow(args.getString("id"), java.io.File(path), env)
                    }
                    val out = text("exit=$code\n$digest")
                    if (code != 0) out.put("isError", true) else out
                }
                "media_ffmpeg_run" -> {
                    val ffArgs = args.optString("args").trim()
                    if (ffArgs.isEmpty()) return error("args is required")
                    val safety = ai.antigem.data.automation.DeviceSafetyPolicy.classifyShellCommand("ffmpeg $ffArgs")
                    if (safety.blocked) return error("Safety policy blocked ffmpeg command: ${safety.reason}")
                    val path = IdeDaemonManager.activeProject.value?.path
                        ?: ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context).absolutePath
                    val out = buildTestDigest(JSONObject().put("command", "ffmpeg $ffArgs").put("timeout_seconds", 240))
                    if (!out.optBoolean("isError", false)) {
                        ai.antigem.data.ipc.ProEventBus.publish("media.render.done", "ffmpeg $ffArgs", "media")
                    }
                    out
                }
                "voice_engine_status" -> {
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                    val s = VoiceEngineRouter.status(home)
                    json(JSONObject()
                        .put("active_tier", s.activeTier.name)
                        .put("label", s.activeTier.label)
                        .put("offline_pack_ready", s.offlinePackReady)
                        .put("models_dir", s.modelsDir)
                        .put("lexicon_rule_count", s.lexiconRuleCount))
                }
                "voice_lexicon_add" -> {
                    VoiceLexiconFixer.addRule(args.getString("heard"), args.getString("replacement"))
                    text("Added lexicon rule: \"${args.getString("heard")}\" -> \"${args.getString("replacement")}\"")
                }
                "voice_lexicon_list" -> {
                    val rules = VoiceLexiconFixer.listRules()
                    text(rules.entries.joinToString("\n") { "\"${it.key}\" -> \"${it.value}\"" })
                }
                "provider_vault_list" -> {
                    val list = ai.antigem.data.pro.ProviderVault.providers.value
                    json(JSONObject().apply {
                        put("count", list.size)
                        put("providers", JSONArray().apply {
                            list.forEach { p ->
                                put(JSONObject()
                                    .put("id", p.id)
                                    .put("name", p.name)
                                    .put("base_url", p.baseUrl)
                                    .put("model", p.model)
                                    .put("has_api_key", p.hasApiKey))
                            }
                        })
                    })
                }
                "provider_vault_save" -> {
                    ai.antigem.data.pro.ProviderVault.save(
                        context = context,
                        id = args.getString("id"),
                        name = args.optString("name"),
                        baseUrl = args.getString("base_url"),
                        model = args.getString("model"),
                        apiKey = args.optString("api_key")
                    )
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                    val exportMsg = ai.antigem.data.pro.ProviderVault.exportOpenCodeSnippet(home, context)
                        .getOrElse { it.message ?: "Saved (export skipped)" }
                    text("Saved provider '${args.getString("id")}'. $exportMsg")
                }
                "worktree_create" -> {
                    val path = IdeDaemonManager.activeProject.value?.path ?: return error("No active project open in IDE.")
                    val (code, out) = withContext(Dispatchers.IO) {
                        ai.antigem.data.pro.WorktreeManager.create(java.io.File(path), args.getString("name"))
                    }
                    if (code == 0) text(out) else error(out)
                }
                "worktree_list" -> {
                    val path = IdeDaemonManager.activeProject.value?.path ?: return error("No active project open in IDE.")
                    val (code, out) = withContext(Dispatchers.IO) {
                        ai.antigem.data.pro.WorktreeManager.list(java.io.File(path))
                    }
                    if (code == 0) text(out) else error(out)
                }
                "worktree_remove" -> {
                    val path = IdeDaemonManager.activeProject.value?.path ?: return error("No active project open in IDE.")
                    val (code, out) = withContext(Dispatchers.IO) {
                        ai.antigem.data.pro.WorktreeManager.remove(java.io.File(path), args.getString("name"), args.optBoolean("force", false))
                    }
                    if (code == 0) text(out.ifBlank { "Worktree removed." }) else error(out)
                }
                "provider_vault_sync_all" -> {
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                    ai.antigem.data.pro.ProviderVault.exportAllAgents(home, context)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Export failed") })
                }
                "swarm_spawn_parallel" -> swarmSpawnParallel(args, caller)
                "swarm_collect_results" -> swarmCollectResults(args)
                "rust_vs_kotlin_bench" -> {
                    val res = withContext(Dispatchers.Default) {
                        ai.antigem.data.pro.AntiproBenchmark.run(args.optInt("iterations", 100))
                    }
                    text(res.formatSummary())
                }
                "jarvis_list_permissions" -> listPermissions(caller)
                "jarvis_resolve_permission" -> text(
                    JarvisController.resolve(
                        args.optString("key").ifBlank { null }, args.optBoolean("approve"), args.optBoolean("all"), args.optString("reason").ifBlank { null }, caller
                    )
                )
                "jarvis_open_screen" -> {
                    val s = args.optString("screen").lowercase()
                    if (s !in listOf("chat", "ide", "terminal", "browser", "notes", "files")) return error("Unknown screen $s")
                    JarvisController.vm.requestViewMode(s.uppercase())
                    text("Opened $s.")
                }
                "jarvis_ide_list_projects" -> ideListProjects(args)
                "jarvis_ide_open_project" -> ideOpenProject(args)
                "jarvis_ide_open_file" -> ideOpenFile(args)
                "jarvis_ide_close_file" -> ideCloseFile(args)
                "jarvis_ide_get_open_files" -> json(openFilesJson())
                "jarvis_github_status" -> githubStatus(context)
                "jarvis_github_list_repos" -> githubListRepos(context, args)
                "jarvis_github_clone" -> githubClone(context, args)
                "jarvis_github_create_repo" -> githubCreateRepo(context, args)
                "jarvis_gitlab_status" -> gitlabStatus(context)
                "jarvis_gitlab_list_repos" -> gitlabListRepos(context, args)
                "jarvis_gitlab_clone" -> gitlabClone(context, args)
                "jarvis_gitlab_create_repo" -> gitlabCreateRepo(context, args)
                "jarvis_new_session" -> {
                    if (textChat) return error("Only the voice Jarvis chat starts over by itself. For a fresh start here the user opens a new Jarvis chat.")
                    JarvisController.newSession(args.optBoolean("carry_over", true))
                    text("The next message starts a fresh Jarvis chat.")
                }
                "jarvis_memory_read" -> text(JarvisPreferences.memory.value.ifBlank { "(empty)" })
                "jarvis_memory_write" -> {
                    val t = args.optString("text").trim()
                    val next = if (args.optString("mode") == "append" && JarvisPreferences.memory.value.isNotBlank()) JarvisPreferences.memory.value + "\n" + t else t
                    JarvisPreferences.memory.set(next.take(4000))
                    text("Saved.")
                }
                "phone_agent_status" -> {
                    val shizukuReady = ai.antigem.data.adb.ShizukuShell.notReadyMessage() == null
                    val out = JSONObject()
                        .put("accessibility_connected", ai.antigem.data.automation.AutomationAccessibilityService.instance != null)
                        .put("shizuku_ready", shizukuReady)
                        .put("shizuku_note", ai.antigem.data.adb.ShizukuShell.notReadyMessage() ?: "ready")
                        .put("notification_access_enabled", ai.antigem.data.automation.PhoneAgentNotifications.isAccessEnabled(context))
                        .put("notification_listener_connected", ai.antigem.data.automation.PhoneAgentNotifications.isConnected())
                        .put("saved_macros", ai.antigem.data.automation.UiMacroStore.list().size)
                        .put("shortcuts", org.json.JSONArray(ai.antigem.data.automation.AndroidIntentShortcuts.supported))
                    json(out)
                }
                "phone_app_open" -> {
                    val appQuery = args.optString("app").trim()
                    if (appQuery.isEmpty()) return error("Missing 'app' parameter.")
                    ai.antigem.data.automation.AndroidIntentShortcuts.openApp(context, appQuery)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Failed to open app.") })
                }
                "phone_app_close" -> {
                    val appQuery = args.optString("app").trim()
                    if (appQuery.isEmpty()) return error("Missing 'app' parameter.")
                    ai.antigem.data.automation.PhoneFastPathRouter.execute(
                        context,
                        ai.antigem.data.automation.PhoneFastPathRouter.Action.CloseApp(appQuery)
                    ).fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Failed to close app.") })
                }
                "phone_app_list" -> {
                    val q = args.optString("query").trim().lowercase()
                    val cap = args.optInt("limit", 40).coerceIn(1, 200)
                    val apps = ai.antigem.data.automation.AndroidIntentShortcuts.listLaunchableApps(context)
                        .filter { q.isEmpty() || it.first.lowercase().contains(q) || it.second.lowercase().contains(q) }
                        .take(cap)
                    val arr = org.json.JSONArray()
                    apps.forEach { (label, pkg) -> arr.put(JSONObject().put("name", label).put("package", pkg)) }
                    json(JSONObject().put("count", arr.length()).put("apps", arr))
                }
                "phone_shortcut_open" -> {
                    val shortcut = args.optString("shortcut").trim()
                    ai.antigem.data.automation.AndroidIntentShortcuts.launch(context, shortcut)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Failed to open shortcut.") })
                }
                "phone_deep_link" -> {
                    val uri = args.optString("uri").trim()
                    ai.antigem.data.automation.AndroidIntentShortcuts.openDeepLink(context, uri)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Failed to open deep link.") })
                }
                "phone_shell_exec" -> {
                    val cmd = args.optString("command").trim()
                    if (cmd.isEmpty()) return error("Missing 'command' parameter.")
                    val confirm = args.optBoolean("confirm", false)
                    val verdict = ai.antigem.data.automation.DeviceSafetyPolicy.classifyShellCommand(cmd)
                    if (verdict.blocked) {
                        return error("Blocked by DeviceSafetyPolicy: ${verdict.reason}")
                    }
                    if (!verdict.allowedWithoutPrompt && !confirm) {
                        return error("State-changing command (${verdict.reason}) requires confirmation (re-call with confirm=true after asking the user).")
                    }
                    val notReady = ai.antigem.data.adb.ShizukuShell.notReadyMessage()
                    if (notReady != null) return error("Shizuku not ready: $notReady")
                    val proc = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ai.antigem.data.adb.ShizukuShell.start(cmd)
                    }
                    val rawOut = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val txt = proc.output.bufferedReader().use { it.readText() }
                        val code = proc.waitFor()
                        "exit=$code\n${txt.take(6000)}"
                    }
                    val safeOut = ai.antigem.data.automation.SensitiveScreenRedactor.redactText(rawOut)
                    text(safeOut)
                }
                "phone_notify_list" -> {
                    val enabled = ai.antigem.data.automation.PhoneAgentNotifications.isAccessEnabled(context)
                    val filter = args.optString("app").trim()
                    val cap = args.optInt("limit", 15).coerceIn(1, 40)
                    val list = ai.antigem.data.automation.PhoneAgentNotifications.recent(cap, filter)
                    val arr = org.json.JSONArray()
                    list.forEach { n ->
                        arr.put(
                            JSONObject()
                                .put("key", n.key)
                                .put("package", n.packageName)
                                .put("title", n.title)
                                .put("text", n.text)
                                .put("posted_at_ms", n.postedAtMs)
                                .put("can_reply", n.canReply)
                        )
                    }
                    json(JSONObject().put("access_enabled", enabled).put("count", arr.length()).put("notifications", arr))
                }
                "phone_notify_reply" -> {
                    val key = args.optString("key").trim()
                    val msg = args.optString("message").trim()
                    ai.antigem.data.automation.PhoneAgentNotifications.reply(context, key, msg)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Reply failed.") })
                }
                "phone_notify_dismiss" -> {
                    val key = args.optString("key").trim()
                    ai.antigem.data.automation.PhoneAgentNotifications.dismiss(key)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Dismiss failed.") })
                }
                "phone_macro_list" -> {
                    val arr = org.json.JSONArray()
                    ai.antigem.data.automation.UiMacroStore.list().forEach { m ->
                        arr.put(
                            JSONObject()
                                .put("name", m.name)
                                .put("description", m.description)
                                .put("package_hint", m.packageHint)
                                .put("runs", m.runCount)
                        )
                    }
                    json(JSONObject().put("count", arr.length()).put("macros", arr))
                }
                "hw_get_controls" -> {
                    val hw = ai.antigem.data.pro.HardwareControlStore.current()
                    json(
                        JSONObject()
                            .put("mic_gain", hw.micGain.toDouble())
                            .put("auto_gain_adaptive", hw.autoGainAdaptive)
                            .put("audio_source", hw.audioSource.name)
                            .put("aec_enabled", hw.aecEnabled)
                            .put("ns_enabled", hw.nsEnabled)
                            .put("agc_enabled", hw.agcEnabled)
                            .put("vad_threshold", hw.vadThreshold.toDouble())
                            .put("barge_in_threshold_rms", hw.bargeInThresholdRms)
                            .put("echo_boost_multiplier", hw.echoBoostMultiplier)
                            .put("short_turn_silence_ms", hw.shortTurnSilenceMs)
                            .put("long_turn_silence_ms", hw.longTurnSilenceMs)
                            .put("self_tune_allowed", hw.selfTuneAllowed)
                            .put("perf_profile", hw.perfProfile.label)
                            .put("ambient_noise_floor", ai.antigem.data.pro.HardwareControlStore.ambientNoiseFloor().toDouble())
                            .put("write_settings_granted", ai.antigem.data.pro.HardwareControlStore.canWriteSystemSettings(context))
                            .put("last_tinyasr_decode_ms", ai.antigem.data.pro.TinyAsrJni.lastDecodeMs.value)
                    )
                }
                "hw_set_control" -> {
                    val key = args.optString("key").trim()
                    val value = args.optString("value").trim()
                    if (key.isEmpty()) return error("Missing 'key' parameter.")
                    if (key.equals("brightness", ignoreCase = true)) {
                        if (!ai.antigem.data.pro.HardwareControlStore.current().selfTuneAllowed) {
                            return error("Jarvis self-tuning is locked by the user.")
                        }
                        val lvl = value.toIntOrNull() ?: return error("Expected integer 10..255 for brightness.")
                        ai.antigem.data.pro.HardwareControlStore.setScreenBrightness(context, lvl)
                            .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Failed to set brightness.") })
                    } else {
                        ai.antigem.data.pro.HardwareControlStore.setKey(key, value, fromAgent = true)
                            .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Failed to update control.") })
                    }
                }
                "hw_auto_calibrate_mic" -> {
                    ai.antigem.data.pro.HardwareControlStore.autoCalibrate(fromAgent = true)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Calibration failed.") })
                }
                "hw_reset_defaults" -> {
                    if (!ai.antigem.data.pro.HardwareControlStore.current().selfTuneAllowed) {
                        return error("Jarvis self-tuning is locked by the user.")
                    }
                    ai.antigem.data.pro.HardwareControlStore.resetDefaults()
                    text("Hardware controls reset to Moto G54 5G defaults.")
                }
                "harness_run" -> {
                    val mode = args.optString("mode", "quick")
                    val report = ai.antigem.data.pro.AntiProHarness.run(mode)
                    json(report.toJson())
                }
                "phone_skill_list" -> {
                    val arr = org.json.JSONArray()
                    ai.antigem.data.pro.AppSkillCardStore.list().forEach { c ->
                        arr.put(
                            JSONObject()
                                .put("id", c.id)
                                .put("package_name", c.packageName)
                                .put("title", c.title)
                                .put("tips", c.tips)
                        )
                    }
                    json(JSONObject().put("count", arr.length()).put("skills", arr))
                }
                "phone_skill_get" -> {
                    val q = args.optString("app").trim()
                    val card = ai.antigem.data.pro.AppSkillCardStore.get(q)
                        ?: return error("No App Skill Card found for '$q'.")
                    json(
                        JSONObject()
                            .put("id", card.id)
                            .put("package_name", card.packageName)
                            .put("title", card.title)
                            .put("deep_links", org.json.JSONArray(card.deepLinks))
                            .put("tips", card.tips)
                    )
                }
                "phone_skill_save" -> {
                    val id = args.optString("id").trim()
                    val pkg = args.optString("package_name").trim()
                    val title = args.optString("title").trim().ifEmpty { id }
                    val tips = args.optString("tips").trim()
                    if (id.isEmpty() || tips.isEmpty()) return error("Missing 'id' or 'tips'.")
                    val saved = ai.antigem.data.pro.AppSkillCardStore.save(id, pkg, title, tips)
                    text("Saved App Skill Card '${saved.title}' (${saved.id}).")
                }
                "phone_vscreen_status" -> {
                    val notReady = ai.antigem.data.adb.ShizukuShell.notReadyMessage()
                    json(
                        JSONObject()
                            .put("shizuku_ready", notReady == null)
                            .put("vscreen_available", notReady == null)
                            .put("note", notReady ?: "VScreen ready via Shizuku background virtual display.")
                    )
                }
                "voice_pipeline_preset" -> {
                    val presetName = args.optString("preset").trim()
                    val preset = ai.antigem.data.pro.HardwareControlStore.VoicePipelinePreset.fromName(presetName)
                    ai.antigem.data.pro.HardwareControlStore.applyVoicePreset(preset, fromAgent = true)
                        .fold(onSuccess = { text(it) }, onFailure = { error(it.message ?: "Failed to set voice preset.") })
                }
                "phone_verify_step" -> {
                    val before = args.optString("before")
                    val after = args.optString("after")
                    val expected = args.optString("expected")
                    val v = ai.antigem.data.pro.AutonomousGoalLoop.evaluateTransition(before, after, expected)
                    json(
                        JSONObject()
                            .put("status", v.status.name)
                            .put("changed_ratio_percent", v.changedRatioPercent)
                            .put("next_action_hint", v.nextActionHint)
                            .put("diff_summary", v.diffSummary)
                    )
                }
                "web_search_free" -> {
                    val q = args.optString("query").trim()
                    if (q.isEmpty()) return error("Missing 'query' parameter.")
                    val cap = args.optInt("limit", 6).coerceIn(1, 15)
                    val hits = ai.antigem.data.pro.FreeWebSearch.search(q, cap)
                    val arr = org.json.JSONArray()
                    hits.forEach { h ->
                        arr.put(
                            JSONObject()
                                .put("title", h.title)
                                .put("url", h.url)
                                .put("source", h.source)
                        )
                    }
                    json(JSONObject().put("count", arr.length()).put("results", arr))
                }
                "web_fetch_fast" -> {
                    val url = args.optString("url").trim()
                    if (url.isEmpty()) return error("Missing 'url' parameter.")
                    val maxChars = args.optInt("max_chars", 6000).coerceIn(200, 30_000)
                    val md = ai.antigem.data.pro.FreeWebSearch.fetchMarkdown(url, maxChars)
                    if (md.isBlank()) error("Could not fetch readable content from '$url'.")
                    else text(md)
                }
                "web_research_fast" -> {
                    val q = args.optString("query").trim()
                    if (q.isEmpty()) return error("Missing 'query' parameter.")
                    text(ai.antigem.data.pro.FreeWebSearch.researchFast(q))
                }
                "harness_loop_status" -> {
                    if (args.optBoolean("reset", false)) {
                        ai.antigem.data.pro.AgentLoopGuard.reset()
                    }
                    val st = ai.antigem.data.pro.AgentLoopGuard.status()
                    json(
                        JSONObject()
                            .put("tracked_calls", st.trackedCalls)
                            .put("recent_failures", st.recentFailures)
                            .put("loop_alert", st.loopAlert ?: "none")
                            .put("web_cache", ai.antigem.data.pro.FreeWebSearch.cacheStats())
                    )
                }
                "task_create" -> {
                    val title = args.optString("title").trim()
                    if (title.isEmpty()) return error("Missing 'title' parameter.")
                    val blockedBy = args.optString("blocked_by")
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    val node = ai.antigem.data.pro.TaskDagStore.create(
                        title = title,
                        body = args.optString("body"),
                        parentId = args.optString("parent_id").ifBlank { null },
                        blockedBy = blockedBy
                    )
                    json(JSONObject().put("id", node.id).put("title", node.title).put("status", node.status.id))
                }
                "task_ready" -> {
                    val ready = ai.antigem.data.pro.TaskDagStore.ready()
                    val arr = org.json.JSONArray()
                    ready.forEach { n ->
                        arr.put(JSONObject().put("id", n.id).put("title", n.title).put("status", n.status.id))
                    }
                    val out = JSONObject().put("count", arr.length()).put("ready", arr)
                    if (args.optBoolean("tree", false)) {
                        out.put("tree", ai.antigem.data.pro.TaskDagStore.treeSummary())
                    }
                    json(out)
                }
                "task_done" -> {
                    val id = args.optString("id").trim()
                    if (id.isEmpty()) return error("Missing 'id' parameter.")
                    val status = ai.antigem.data.pro.TaskDagStore.Status.fromId(args.optString("status", "done"))
                    val updated = ai.antigem.data.pro.TaskDagStore.setStatus(id, status)
                        ?: return error("Task '$id' not found.")
                    json(JSONObject().put("id", updated.id).put("status", updated.status.id).put("title", updated.title))
                }
                "macro_list" -> {
                    val arr = org.json.JSONArray()
                    ai.antigem.data.pro.MacroReplayStore.list().forEach { m ->
                        arr.put(
                            JSONObject()
                                .put("id", m.id)
                                .put("title", m.title)
                                .put("package", m.packageName)
                                .put("steps", m.steps.size)
                                .put("healthy", m.isHealthy)
                                .put("success_count", m.successCount)
                                .put("fail_count", m.failCount)
                        )
                    }
                    json(JSONObject().put("count", arr.length()).put("macros", arr))
                }
                "macro_tutorial" -> {
                    val id = args.optString("id").trim()
                    if (id.isEmpty()) return error("Missing 'id' parameter.")
                    text(ai.antigem.data.pro.MacroReplayStore.buildTutorialGuide(id))
                }
                "mem_assert" -> {
                    val entity = args.optString("entity").trim()
                    val relation = args.optString("relation").trim()
                    val value = args.optString("value").trim()
                    if (entity.isEmpty() || relation.isEmpty() || value.isEmpty()) {
                        return error("Missing 'entity', 'relation', or 'value'.")
                    }
                    val edge = ai.antigem.data.pro.TemporalMemoryGraph.assertFact(entity, relation, value, source = "jarvis")
                    ai.antigem.data.pro.SemanticMemoryIndex.upsert(
                        id = "mem:${edge.id}",
                        source = "memory",
                        text = "${edge.entity} ${edge.relation}: ${edge.value}"
                    )
                    json(JSONObject().put("id", edge.id).put("entity", edge.entity).put("relation", edge.relation).put("value", edge.value))
                }
                "fix_record" -> {
                    val symptom = args.optString("symptom").trim()
                    val fix = args.optString("fix").trim()
                    if (symptom.isEmpty() || fix.isEmpty()) return error("Missing 'symptom' or 'fix'.")
                    val rootCause = args.optString("root_cause")
                    val tags = args.optString("tags")
                    val entry = ai.antigem.data.pro.TemporalMemoryGraph.recordFix(
                        symptom = symptom,
                        rootCause = rootCause,
                        fix = fix,
                        tags = tags
                    )
                    ai.antigem.data.pro.SemanticMemoryIndex.upsert(
                        id = "fix:${entry.id}",
                        source = "fix",
                        text = "symptom: ${entry.symptom} | root_cause: $rootCause | fix: ${entry.fix} | tags: ${entry.tags}"
                    )
                    json(JSONObject().put("id", entry.id).put("symptom", entry.symptom).put("tags", entry.tags))
                }
                "fix_find" -> {
                    val q = args.optString("query").trim()
                    val cap = args.optInt("limit", 5).coerceIn(1, 20)
                    val arr = org.json.JSONArray()
                    ai.antigem.data.pro.TemporalMemoryGraph.findFixes(q, cap).forEach { f ->
                        arr.put(
                            JSONObject()
                                .put("id", f.id)
                                .put("symptom", f.symptom)
                                .put("root_cause", f.rootCause)
                                .put("fix", f.fix)
                                .put("tags", f.tags)
                        )
                    }
                    json(JSONObject().put("count", arr.length()).put("fixes", arr))
                }
                "trace_summary" -> {
                    val s = ai.antigem.data.pro.AgentTraceStore.summarize()
                    json(
                        JSONObject()
                            .put("count", s.count)
                            .put("error_count", s.errorCount)
                            .put("p50_total_ms", s.p50TotalMs)
                            .put("p95_total_ms", s.p95TotalMs)
                            .put("tokens_in", s.totalTokensIn)
                            .put("tokens_out", s.totalTokensOut)
                    )
                }
                "semantic_search" -> {
                    val q = args.optString("query").trim()
                    if (q.isEmpty()) return error("Missing 'query'.")
                    val cap = args.optInt("limit", 5).coerceIn(1, 25)
                    val arr = org.json.JSONArray()
                    ai.antigem.data.pro.SemanticMemoryIndex.search(q, cap).forEach { hit ->
                        arr.put(
                            JSONObject()
                                .put("id", hit.id)
                                .put("source", hit.source)
                                .put("text", hit.text)
                                .put("score", hit.score.toDouble())
                        )
                    }
                    json(JSONObject().put("count", arr.length()).put("indexed", ai.antigem.data.pro.SemanticMemoryIndex.size()).put("hits", arr))
                }
                "semantic_upsert" -> {
                    val id = args.optString("id").trim()
                    val source = args.optString("source").trim().ifEmpty { "note" }
                    val text = args.optString("text").trim()
                    if (id.isEmpty() || text.isEmpty()) return error("Missing 'id' or 'text'.")
                    ai.antigem.data.pro.SemanticMemoryIndex.upsert(id, source, text)
                    json(JSONObject().put("id", id).put("source", source).put("indexed", ai.antigem.data.pro.SemanticMemoryIndex.size()))
                }
                "calendar_upcoming" -> {
                    val hasPerm = ai.antigem.data.automation.PersonalIntegrationsHelper.hasCalendarPermission(context)
                    val maxCount = args.optInt("max_count", 10).coerceIn(1, 50)
                    val windowHours = args.optLong("window_hours", 72L).coerceIn(1L, 720L)
                    val arr = org.json.JSONArray()
                    if (hasPerm) {
                        ai.antigem.data.automation.PersonalIntegrationsHelper.upcomingEvents(context, maxCount, windowHours).forEach { ev ->
                            arr.put(JSONObject().put("title", ev.title).put("start_ms", ev.startMs).put("end_ms", ev.endMs))
                        }
                    }
                    json(JSONObject().put("permission_granted", hasPerm).put("count", arr.length()).put("events", arr))
                }
                "contacts_find" -> {
                    val q = args.optString("query").trim()
                    if (q.isEmpty()) return error("Missing 'query'.")
                    val hasPerm = ai.antigem.data.automation.PersonalIntegrationsHelper.hasContactsPermission(context)
                    val maxCount = args.optInt("max_count", 10).coerceIn(1, 50)
                    val arr = org.json.JSONArray()
                    if (hasPerm) {
                        ai.antigem.data.automation.PersonalIntegrationsHelper.findContacts(context, q, maxCount).forEach { c ->
                            arr.put(JSONObject().put("name", c.name).put("phone", c.phone))
                        }
                    }
                    json(JSONObject().put("permission_granted", hasPerm).put("count", arr.length()).put("contacts", arr))
                }
                "saf_list" -> {
                    val uris = ai.antigem.data.automation.PersonalIntegrationsHelper.persistedSafUris(context)
                    val arr = org.json.JSONArray()
                    uris.forEach { arr.put(it) }
                    json(JSONObject().put("count", arr.length()).put("uris", arr))
                }
                "offline_queue_status" -> {
                    val pending = ai.antigem.data.pro.OfflineActionQueue.pending()
                    val arr = org.json.JSONArray()
                    pending.take(20).forEach { item ->
                        arr.put(
                            JSONObject()
                                .put("id", item.id)
                                .put("kind", item.kind)
                                .put("attempts", item.attempts)
                                .put("max_attempts", item.maxAttempts)
                                .put("created_at_ms", item.createdAtMs)
                        )
                    }
                    json(JSONObject().put("pending_count", pending.size).put("items", arr))
                }
                "search_tools" -> {
                    val q = args.optString("query").trim().lowercase()
                    val cap = args.optInt("limit", 15).coerceIn(1, 50)
                    val jarvisArr = tools()
                    val matches = org.json.JSONArray()
                    for (i in 0 until jarvisArr.length()) {
                        if (matches.length() >= cap) break
                        val t = jarvisArr.optJSONObject(i) ?: continue
                        val tName = t.optString("name")
                        val desc = t.optString("description")
                        if (q.isEmpty() || tName.lowercase().contains(q) || desc.lowercase().contains(q)) {
                            matches.put(JSONObject().put("name", tName).put("server", "jarvis").put("description", desc.take(120)))
                        }
                    }
                    json(
                        JSONObject()
                            .put("count", matches.length())
                            .put("matches", matches)
                            .put("deferred_index", ai.antigem.data.pro.DeferredMcpCatalog.compactIndex(q))
                            .put("tokens_saved_per_turn", ai.antigem.data.pro.DeferredMcpCatalog.estimatedTokensSavedPerTurn())
                    )
                }
                "get_tool_schema" -> {
                    val target = args.optString("name").trim()
                    if (target.isEmpty()) return error("Missing 'name'.")
                    val jarvisArr = tools()
                    var found: JSONObject? = null
                    for (i in 0 until jarvisArr.length()) {
                        val t = jarvisArr.optJSONObject(i) ?: continue
                        if (t.optString("name") == target) { found = t; break }
                    }
                    if (found != null) {
                        json(JSONObject().put("name", target).put("server", "jarvis").put("schema", found))
                    } else {
                        val deferred = ai.antigem.data.pro.DeferredMcpCatalog.describeTool(target)
                        if (deferred != null) {
                            val schemaObj = try { JSONObject(deferred) } catch (_: Throwable) { JSONObject().put("raw", deferred) }
                            json(JSONObject().put("name", target).put("server", "deferred_ipc").put("schema", schemaObj))
                        } else {
                            error("Unknown tool schema: $target")
                        }
                    }
                }
                else -> {
                    toolOk = false
                    error("Unknown tool $name")
                }
            }
        } catch (e: Exception) {
            toolOk = false
            error("$name failed: ${e.message ?: e.javaClass.simpleName}")
        }.also { res ->
            if (res.optBoolean("isError", false)) toolOk = false
            if (guardInv != null) {
                ai.antigem.data.guard.AntiproGuardEngine.observeOutcome(
                    guardInv,
                    ai.antigem.data.guard.ToolOutcome(
                        success = toolOk,
                        exitCode = if (toolOk) 0 else 1,
                        errorHash = if (toolOk) null else ai.antigem.data.guard.GuardHash.sha256Hex16(name),
                        isVerifier = false
                    )
                )
            }
            if (name != "trace_summary") {
                val toolMs = ((System.nanoTime() - toolStartNs) / 1_000_000L).coerceAtLeast(0L)
                ai.antigem.data.pro.AgentTraceStore.record(
                    name = "jarvis.tool.$name",
                    provider = "jarvis",
                    toolMs = toolMs,
                    totalMs = toolMs,
                    ok = toolOk
                )
            }
        }
    }

    // ---------------- helpers

    private val vm get() = JarvisController.vm

    /** The card line for a tool, so the user sees progress even when the model forgets jarvis_status. */
    private fun friendlyStatus(name: String, args: JSONObject): String? = when (name) {
        "jarvis_speak", "jarvis_ask", "jarvis_status", "jarvis_stop_all", "jarvis_list_timers", "jarvis_ignore", "jarvis_help" -> null
        "jarvis_get_state" -> "Checking what's on screen"
        "jarvis_get_usage" -> "Checking your usage"
        "jarvis_task_start" -> "Starting ${args.optString("title").take(30).ifBlank { "a task" }}"
        "jarvis_task_list", "jarvis_task_get" -> "Checking your tasks"
        "jarvis_task_reply" -> "Updating the task"
        "jarvis_task_answer" -> "Answering the task"
        "jarvis_task_stop" -> "Stopping the task"
        "phone_agent_status" -> "Checking phone agent status"
        "phone_app_open" -> "Opening ${args.optString("app").take(24)}"
        "phone_app_close" -> "Closing ${args.optString("app").take(24)}"
        "phone_app_list" -> "Listing installed apps"
        "phone_shortcut_open" -> "Opening ${args.optString("shortcut").take(24)}"
        "phone_deep_link" -> "Opening link"
        "phone_shell_exec" -> "Running phone command"
        "phone_notify_list" -> "Reading notifications"
        "phone_notify_reply" -> "Replying to notification"
        "phone_notify_dismiss" -> "Dismissing notification"
        "phone_macro_list" -> "Checking saved macros"
        "jarvis_task_open" -> "Opening the task"
        "jarvis_task_close" -> "Closing the task"
        "jarvis_mission_set" -> "Planning the mission"
        "jarvis_mission_update", "jarvis_mission_get" -> "Updating the mission"
        "jarvis_team_create", "jarvis_team_list", "jarvis_team_delete" -> "Organizing teams"
        "jarvis_app_guide" -> "Looking it up"
        "jarvis_get_config" -> "Reading your setup"
        "jarvis_open_settings" -> "Opening settings"
        "jarvis_list_chats", "jarvis_search_chats" -> "Looking through your chats"
        "jarvis_get_chat", "jarvis_read_chat" -> "Reading a chat"
        "jarvis_new_chat" -> "Starting a new chat"
        "jarvis_send_to_chat" -> "Sending your message"
        "jarvis_stop_chat" -> "Stopping the chat"
        "jarvis_open_chat" -> "Opening the chat"
        "jarvis_rename_chat", "jarvis_fork_chat", "jarvis_delete_chat" -> "Updating the chat"
        "jarvis_list_models" -> "Checking models"
        "jarvis_set_model" -> "Switching model"
        "jarvis_set_effort", "jarvis_set_thinking", "jarvis_set_permission_mode" -> "Changing chat settings"
        "jarvis_get_setting", "jarvis_set_setting" -> "Updating settings"
        "jarvis_list_permissions" -> "Checking approvals"
        "jarvis_resolve_permission" -> "Handling an approval"
        "jarvis_open_screen" -> "Opening ${args.optString("screen")}"
        "jarvis_ide_list_projects" -> "Looking at your projects"
        "jarvis_ide_open_project" -> "Opening ${args.optString("project").take(30)}"
        "jarvis_ide_open_file" -> "Opening ${args.optString("file").substringAfterLast('/').take(30)}"
        "jarvis_ide_close_file", "jarvis_ide_get_open_files" -> "Checking the editor"
        "jarvis_ide_search_code" -> "Searching the code"
        "jarvis_open_url" -> "Opening the page"
        "jarvis_set_timer", "jarvis_cancel_timer" -> "Setting a timer"
        "jarvis_get_health" -> "Checking the system"
        "jarvis_github_status" -> "Checking GitHub"
        "jarvis_github_list_repos" -> "Looking at your repositories"
        "jarvis_github_clone" -> "Cloning ${args.optString("repo").substringAfterLast('/').removeSuffix(".git").take(30)}"
        "jarvis_github_create_repo" -> "Creating ${args.optString("name").take(30)} on GitHub"
        "jarvis_gitlab_status" -> "Checking GitLab"
        "jarvis_gitlab_list_repos" -> "Looking at your GitLab projects"
        "jarvis_gitlab_clone" -> "Cloning ${args.optString("repo").substringAfterLast('/').removeSuffix(".git").take(30)}"
        "jarvis_gitlab_create_repo" -> "Creating ${args.optString("name").take(30)} on GitLab"
        "jarvis_new_session" -> "Starting fresh"
        "jarvis_memory_read", "jarvis_memory_write" -> "Updating memory"
        else -> null
    }

    private fun health(): JSONObject {
        val sys = vm.agyBackend.systemConnectionState.value
        val claude = vm.claudeAccount.status.value
        return json(JSONObject().apply {
            put("ide_bridge", if (sys.isBridgeOnline) "online" else "offline")
            put("antigravity_hub", if (sys.isHubOnline) "online" else "offline")
            put("file_server", IdeDaemonManager.status.value.name.lowercase())
            put("claude_code", JSONObject().apply {
                if (claude == null) put("state", "unknown")
                else {
                    put("installed", claude.installed)
                    claude.version?.let { put("version", it) }
                    (claude.error ?: claude.auth_error)?.let { put("problem", it) }
                }
                put("status", vm.claudeAccount.state.value.label)
            })
            put("jarvis", JSONObject().put("agent", JarvisPreferences.agent.value.lowercase())
                .put("voice_engine", JarvisPreferences.voices.current.value.provider.id).put("mic_allowed", JarvisController.hasMic())
                .put("quiet_mode", JarvisPreferences.quietMode.value))
            JarvisVoice.lastError.value?.let { put("voice_problem", it) }
        })
    }

    private suspend fun ideSearchCode(args: JSONObject): JSONObject {
        val q = args.optString("query").trim()
        if (q.isEmpty()) return error("query is empty")
        val dirArg = args.optString("project").trim()
        val dir = if (dirArg.isEmpty()) IdeDaemonManager.activeProject.value?.path
        else (findProject(dirArg) ?: return error("No project matches \"$dirArg\".")).path
        if (dir == null) return error("No project is open. Use jarvis_ide_open_project first.")
        val hits = IdeApiClient.searchCode(q, dir)
        return json(pagedJson("matches", hits.map {
            JSONObject().put("file", it.path.removePrefix(dir).trimStart('/')).put("line", it.lineNumber).put("text", it.lineText.trim().take(160))
        }, args))
    }

    private fun json(o: JSONObject) = text(o.toString(2))
    private fun text(message: String) = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
    private fun error(message: String) = text(message).put("isError", true)

    private fun ago(ms: Long): String {
        if (ms <= 0) return "unknown"
        val s = (System.currentTimeMillis() - ms) / 1000
        return when {
            s < 60 -> "just now"
            s < 3600 -> "${s / 60} min ago"
            s < 86400 -> "${s / 3600} h ago"
            else -> "${s / 86400} days ago"
        }
    }

    private fun inText(ms: Long): String {
        val m = (ms - System.currentTimeMillis()) / 60000
        return when {
            m <= 0 -> "now"
            m < 60 -> "$m min"
            m < 24 * 60 -> "${m / 60} h ${m % 60} min"
            else -> "${m / (24 * 60)} days ${(m % (24 * 60)) / 60} h"
        }
    }

    private fun parseIso(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(s.take(19))?.time
        }.getOrNull()
    }

    /** The chat id meant by args.id: a task's (also shortened), a chat's (also shortened, when unique), else as given; none = the chat on screen. */
    private fun resolveId(args: JSONObject): String? =
        args.optString("id").trim().ifBlank { null }?.let { given ->
            JarvisTasks.find(given)?.id ?: given.takeIf { g -> vm.allConversations.value.any { it.id == g } }
                ?: given.takeIf { it.length >= 6 }?.let { g -> vm.allConversations.value.filter { it.id.startsWith(g) }.singleOrNull()?.id }
                ?: given
        } ?: vm.currentConversation.value?.id

    private fun claudeOnScreen() =
        if (vm.currentConversation.value?.agent == AgentKind.CLAUDE) vm.claudeBackend else null

    private fun convJson(c: Conversation) = JSONObject().apply {
        put("id", c.id)
        put("title", c.title)
        put("agent", c.agent.name.lowercase())
        put("running", c.isRunning)
        put("project", c.workspaceUri.removePrefix("file://").trimEnd('/').substringAfterLast('/'))
        if (c.modelId.isNotBlank()) put("model", c.modelId)
        put("updated", ago(c.updatedAt))
        if (JarvisPreferences.isJarvisChat(c.id)) put("jarvis_chat", true)
        if (JarvisTasks.isTask(c.id)) put("task", true)
        if (vm.currentConversation.value?.id == c.id) put("on_screen", true)
    }

    private fun pageArgs(args: JSONObject): Triple<Int, Int, Int> {
        val l = args.optInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val off = if (args.has("page")) (args.optInt("page", 1).coerceAtLeast(1) - 1) * l else args.optInt("offset", 0).coerceAtLeast(0)
        return Triple(l, off, off / l + 1)
    }

    private fun pagedJson(key: String, items: List<JSONObject>, args: JSONObject, extra: JSONObject.() -> Unit = {}): JSONObject {
        val (l, off, page) = pageArgs(args)
        val slice = items.drop(off).take(l)
        val more = off + slice.size < items.size
        return JSONObject().apply {
            put("total", items.size); put("offset", off); put("limit", l); put("page", page)
            put("pages", if (items.isEmpty()) 0 else (items.size + l - 1) / l)
            put("has_more", more)
            if (more) put("next_offset", off + slice.size)
            put(key, JSONArray().apply { slice.forEach { put(it) } })
            extra()
        }
    }

    // ---------------- tasks

    private fun agentArg(raw: String): AgentKind = when (raw.lowercase()) {
        "claude" -> AgentKind.CLAUDE
        "agy", "antigravity" -> AgentKind.AGY
        "opencode" -> AgentKind.OPENCODE
        "codex" -> AgentKind.CODEX
        "dsh", "deepseek", "deepseek harness" -> AgentKind.DSH
        // (never the on-device chat: it can't run tasks)
        else -> vm.newChatAgent.value.takeIf { it in vm.enabledAgents.value && it != AgentKind.LOCAL }
            ?: vm.enabledAgents.value.firstOrNull { it != AgentKind.LOCAL } ?: AgentKind.CLAUDE
    }

    /** The task [id] if [caller] directs it; otherwise the error to return (each Jarvis chat directs only its own tasks). */
    private fun owned(id: String, caller: String): Pair<JarvisTasks.Task?, JSONObject?> {
        val t = JarvisTasks.find(id.trim()) ?: return null to error("No task with that id. Use jarvis_task_list.")
        val owner = JarvisManagers.ownerOrVoice(t.owner)
        if (owner != caller) {
            return null to error("That task belongs to ${JarvisManagers.nameOf(owner)}. Each Jarvis chat directs only its own tasks; start your own with jarvis_task_start if you need this work.")
        }
        return t to null
    }

    /** Why [caller] must leave chat [id] alone: another Jarvis chat, or a task another Jarvis chat directs. Null: it may act. */
    private fun foreign(id: String, caller: String): String? {
        JarvisManagers.keyForChat(id)?.let { key ->
            return "That is ${JarvisManagers.nameOf(key)}. Jarvis chats don't control each other's chats."
        }
        val t = JarvisTasks.find(id)?.takeIf { it.id == id } ?: return null
        val owner = JarvisManagers.ownerOrVoice(t.owner)
        return if (owner != caller) "That chat is a task of ${JarvisManagers.nameOf(owner)}: only that Jarvis chat directs it." else null
    }

    private fun agentName(agent: AgentKind) = when (agent) { AgentKind.CLAUDE -> "Claude Code"; AgentKind.OPENCODE -> "OpenCode"; AgentKind.CODEX -> "Codex"; AgentKind.AGY -> "Antigravity"; AgentKind.LOCAL -> "On-device"; AgentKind.DSH -> "DeepSeek Harness" }

    /** Hidden in front of every task's goal: how a sub-agent of Jarvis works and reports, and its team's role. */
    private fun subAgentBrief(team: JarvisManagers.Team?): String = buildString {
        append("You are a sub-agent of Jarvis, the lead agent of the AntiGem app, which delegated this task to you. Work on it on your own until it is ")
        append("completely done: do not stop halfway to ask for confirmation, and ask a question only when you are truly blocked (it reaches Jarvis). ")
        append("Verify your work (build, tests, or running it) where that makes sense. Finish with a short report: what you did, the files you changed, ")
        append("how you verified it, and anything left open, risky or needing a decision. ")
        append("The jarvis_mcp tools (jarvis_*) belong to Jarvis, not to you: do not call them.")
        if (team != null) {
            append("\n\nYour team: ${team.name}.")
            if (team.role.isNotBlank()) append(" Your role: ${team.role}")
        }
    }

    private suspend fun taskStart(args: JSONObject, caller: String): JSONObject {
        val goal = args.optString("goal").trim()
        if (goal.isEmpty()) return error("goal is required")
        val teamArg = args.optString("team").trim()
        val team = JarvisManagers.team(caller, teamArg)
        if (teamArg.isNotEmpty() && team == null) {
            val have = JarvisManagers.of(caller).teams.joinToString(", ") { it.name }
            return error("No team \"$teamArg\". " + if (have.isBlank()) "Create it first with jarvis_team_create." else "Your teams: $have.")
        }
        val agent = agentArg(args.optString("agent").ifBlank { team?.agent?.name?.lowercase().orEmpty() })
        if (agent !in vm.enabledAgents.value) return error("${agentName(agent)} is turned off (Settings → Agents).")
        val projectArg = args.optString("project").trim().ifBlank { team?.project.orEmpty() }
        val project = if (projectArg.isBlank()) null else findProject(projectArg) ?: return error("No project matches \"$projectArg\". Use jarvis_ide_list_projects.")
        val modelArg = args.optString("model").trim().ifBlank { if (team != null && team.agent == agent) team.model else "" }
        val model = modelArg.takeIf { it.isNotEmpty() }?.let { findModel(it, modelsFor(agent))?.id ?: return error("No ${agent.name.lowercase()} model matches \"$it\".") }
        val effort = effortArg(args, agent, model).getOrElse { return error(it.message ?: "Unknown effort") }
        val t = JarvisTasks.start(
            agent, goal, args.optString("title").ifBlank { null }, model, project?.path,
            owner = caller, team = team?.name.orEmpty(), brief = subAgentBrief(team), effort = effort
        )
        // work started: the autopilot's patience starts over
        JarvisManagers.resetNudges(caller)
        if (args.optBoolean("open")) {
            delay(2500)
            vm.selectConversation(t.id, t.agent)
            vm.requestViewMode("CHAT")
        }
        return json(JSONObject().put("task_id", t.id).put("title", t.title).put("agent", agent.name.lowercase()).put("status", "started")
            .apply { if (team != null) put("team", team.name) }
            .put("note", NO_WAIT_NOTE))
    }

    private val polls = java.util.concurrent.ConcurrentHashMap<String, MutableList<Long>>()

    /** Counts a status check; true when it is more than [limit] in [windowMs] (the model is polling). */
    private fun polling(key: String, limit: Int, windowMs: Long): Boolean {
        val now = System.currentTimeMillis()
        val l = polls.getOrPut(key) { java.util.Collections.synchronizedList(ArrayList()) }
        synchronized(l) {
            l.removeAll { now - it > windowMs }
            l += now
            return l.size > limit
        }
    }

    /** "a\nb" or "a; b" or a JSON array → the list of lines (numbering and bullets taken off). */
    private fun linesArg(args: JSONObject, key: String): List<String> {
        val v = args.opt(key) ?: return emptyList()
        val raw = when (v) {
            is JSONArray -> (0 until v.length()).map { v.optString(it) }
            else -> v.toString().let { s -> if (s.contains('\n')) s.split('\n') else s.split(';') }
        }
        return raw.map { it.trim().removePrefix("-").removePrefix("*").trim().replace(Regex("^\\d+[.)]\\s*"), "") }.filter { it.isNotBlank() }
    }

    private fun missionSet(args: JSONObject, caller: String): JSONObject {
        val goal = args.optString("goal").trim()
        if (goal.isEmpty()) return error("goal is required")
        val steps = linesArg(args, "steps")
        val autopilot = if (args.has("autopilot") && !args.isNull("autopilot")) args.optBoolean("autopilot") else null
        JarvisManagers.setMission(caller, goal, args.optString("done_when"), steps, autopilot)
        return text("Mission set with ${steps.size} step(s). It is shown to the user and repeated to you with every message.\n\n" + JarvisManagers.brief(caller))
    }

    private fun missionUpdate(args: JSONObject, caller: String): JSONObject {
        if (JarvisManagers.of(caller).mission.isEmpty) return error("There is no mission yet. Start one with jarvis_mission_set.")
        val step = if (args.has("step") && !args.isNull("step")) args.optInt("step") else null
        val stepStatus = args.optString("step_status").trim().lowercase().takeIf { it in setOf("todo", "doing", "done", "blocked") }
        val status = args.optString("status").trim().lowercase().ifBlank { null }
        val autopilot = if (args.has("autopilot") && !args.isNull("autopilot")) args.optBoolean("autopilot") else null
        val changed = JarvisManagers.updateMission(
            caller, step, stepStatus, args.optString("note").ifBlank { null }, linesArg(args, "add_steps"),
            status, autopilot, if (args.has("notes")) args.optString("notes") else null
        )
        val m = JarvisManagers.of(caller).mission
        val tail = if (m.status == "done") " The mission is done: report the result to the user." else ""
        return text("Updated: $changed. ${m.doneCount}/${m.steps.size} steps done.$tail")
    }

    private suspend fun teamCreate(args: JSONObject, caller: String): JSONObject {
        val name = args.optString("name").trim().take(30)
        if (name.isEmpty()) return error("name is required")
        val existing = JarvisManagers.team(caller, name)
        val agent = if (args.optString("agent").isBlank() && existing != null) existing.agent else agentArg(args.optString("agent"))
        if (agent !in vm.enabledAgents.value) return error("${agentName(agent)} is turned off (Settings → Agents).")
        val modelArg = args.optString("model").trim()
        val model = if (modelArg.isEmpty()) existing?.takeIf { it.agent == agent }?.model.orEmpty()
        else findModel(modelArg, modelsFor(agent))?.id ?: return error("No ${agent.name.lowercase()} model matches \"$modelArg\".")
        val projectArg = args.optString("project").trim()
        val project = if (projectArg.isEmpty()) existing?.project.orEmpty()
        else (findProject(projectArg) ?: return error("No project matches \"$projectArg\".")).path
        val team = JarvisManagers.Team(name, agent, model, args.optString("role").trim().ifBlank { existing?.role.orEmpty() }.take(800), project)
        JarvisManagers.upsertTeam(caller, team)
        return text("${if (existing != null) "Updated" else "Created"} team $name (${agent.name.lowercase()}${if (model.isNotBlank()) ", $model" else ""}). " +
            "Give it work with jarvis_task_start(team=\"$name\", goal=…).")
    }

    private fun teamList(caller: String): JSONObject {
        val m = JarvisManagers.of(caller)
        val tasks = JarvisTasks.ownedBy(caller)
        return json(JSONObject().put("teams", JSONArray().apply {
            m.teams.forEach { t ->
                put(JSONObject().put("name", t.name).put("agent", t.agent.name.lowercase()).put("model", t.model.ifBlank { "default" })
                    .put("role", t.role).put("project", t.project.substringAfterLast('/').ifBlank { "active project" })
                    .put("running_tasks", tasks.count { it.team.equals(t.name, true) && it.active }))
            }
        }))
    }

    private fun taskJson(t: JarvisTasks.Task) = JSONObject().apply {
        put("id", t.id); put("title", t.title); put("agent", t.agent.name.lowercase()); put("state", t.state.label)
        if (t.team.isNotBlank()) put("team", t.team)
        put("started", ago(t.createdAt)); put("last_change", ago(t.updatedAt))
        if (t.note.isNotBlank()) put("note", t.note)
        if (t.project.isNotBlank()) put("project", t.project.substringAfterLast('/'))
        if (t.followUps > 0) put("follow_ups", t.followUps)
        if (vm.currentConversation.value?.id == t.id) put("on_screen", true)
    }

    private fun taskList(args: JSONObject, caller: String): JSONObject {
        val mine = args.optString("scope", "mine") != "all"
        val all = if (mine) JarvisTasks.ownedBy(caller) else JarvisTasks.tasks.value
        if (all.any { it.active } && polling("list:$caller", 3, 120_000)) return error(POLL_STOP)
        val list = if (args.optBoolean("include_finished", true)) all else all.filter { it.active }
        return json(pagedJson("tasks", list.map { taskJson(it) }, args) {
            put("active", all.count { it.active })
            if (all.any { it.active }) put("reminder", "Do not poll: end your turn, the news of these tasks comes to you by itself.")
        })
    }

    private suspend fun taskGet(args: JSONObject, caller: String): JSONObject {
        val t = JarvisTasks.find(args.optString("id").trim()) ?: return error("No task with that id. Use jarvis_task_list.")
        if (t.active && !t.state.needsUser && polling("get:$caller:${t.id}", 2, 90_000)) return error(POLL_STOP)
        val n = args.optInt("messages", 3).coerceIn(0, 10)
        val max = args.optInt("max_chars", 600).coerceIn(100, 30_000)
        val o = taskJson(t).put("goal", t.goal)
        if (t.result.isNotBlank()) {
            o.put("result", t.result)
            if (t.resultChars > t.result.length) o.put("result_note", "Only the end of a ${t.resultChars}-character reply. All of it: jarvis_read_chat(id=\"${t.id}\", role=\"assistant\", limit=1, max_chars=30000).")
        }
        val pending = JarvisController.allPending().filter { it.chatId == t.id }
        if (pending.isNotEmpty()) o.put("waiting_approvals", JSONArray().apply { pending.forEach { put(JSONObject().put("key", it.key).put("what", it.summary).put("risk", it.risk.name.lowercase())) } })
        JarvisTasks.pendingQuestion(t.id)?.second?.questionnaire?.questions?.firstOrNull()?.let { q ->
            o.put("question", JSONObject().put("text", q.prompt).put("options", JSONArray(q.options.filter { !it.isCustomInput }.map { it.label })))
        }
        if (n > 0) {
            val msgs = (JarvisTasks.backendOf(t.id)?.messages?.value?.takeIf { it.isNotEmpty() } ?: runCatching { JarvisController.readChat(t.id) }.getOrDefault(emptyList()))
                .filter { it.content.isNotBlank() || it.toolCalls.isNotEmpty() }.takeLast(n)
            o.put("latest", JSONArray().apply {
                msgs.forEach { m ->
                    put(JSONObject().put("role", roleName(m)).put("text", cleanText(m.content, max)).apply {
                        m.toolCalls.lastOrNull()?.let { tc -> put("last_tool", "${tc.name} ${tc.command.take(80)} (${tc.status.lowercase()})".trim()) }
                    })
                }
            })
        }
        return json(o)
    }

    // ---------------- state, config and help

    private fun getState(): JSONObject {
        val conv = vm.currentConversation.value
        val tabs = IdeDaemonManager.openTabs.value
        val active = IdeDaemonManager.activeProject.value
        val pending = JarvisController.allPending()
        return json(JSONObject().apply {
            put("screen", JarvisController.screen.value)
            put("ide", JSONObject().apply {
                put("project", active?.let { JSONObject().put("name", it.name).put("path", it.path) } ?: JSONObject.NULL)
                put("active_file", IdeDaemonManager.activeTabPath.value ?: JSONObject.NULL)
                put("open_files", JSONArray().apply { tabs.forEach { put(it.name + if (it.isModified) " (unsaved)" else "") } })
            })
            put("chat_on_screen", conv?.let {
                convJson(it).put("busy", vm.isStreaming.value)
                    .put("model", (if (it.agent == AgentKind.CLAUDE) vm.claudeBackend.selectedModelId.value else vm.agyBackend.selectedModelId.value))
            } ?: JSONObject.NULL)
            put("tasks", JSONArray().apply { JarvisTasks.tasks.value.take(8).forEach { put(taskJson(it)) } })
            put("running_chats", JSONArray().apply {
                vm.allConversations.value.filter { it.isRunning && !JarvisPreferences.isJarvisChat(it.id) }.take(10).forEach { put(convJson(it)) }
            })
            put("pending_permissions", JSONObject().apply {
                put("count", pending.size)
                put("items", JSONArray().apply {
                    pending.take(5).forEach { put(JSONObject().put("key", it.key).put("what", it.summary).put("risk", it.risk.name.lowercase()).put("from", it.source)) }
                })
            })
            put("jarvis", JSONObject().apply {
                put("agent", JarvisPreferences.agent.value.lowercase())
                put("phase", JarvisController.phase.value.name.lowercase())
                put("hands_free", JarvisPreferences.handsFree.value)
                put("quiet_mode", JarvisPreferences.quietMode.value)
                put("auto_send", JarvisPreferences.autoSend.value)
                put("permission_policy", JarvisPreferences.permissionPolicy.value)
                put("chat_messages", JarvisPreferences.currentChatMessages.value)
            })
        })
    }

    private fun appGuide(args: JSONObject): JSONObject {
        val topic = args.optString("topic").trim()
        val hits = JarvisAppGuide.lookup(topic.ifBlank { "overview" })
        if (hits.isEmpty()) return text("Nothing specific about \"$topic\". Topics: ${JarvisAppGuide.topics().joinToString()}. Explain from what you know, and say where in Settings it most likely is.")
        return text(hits.joinToString("\n\n") { "## ${it.topic}\n${it.text}" } + "\n\nExplain it in one or two spoken sentences and offer to open the page.")
    }

    private suspend fun getConfig(args: JSONObject): JSONObject {
        val area = args.optString("area", "overview").lowercase().ifBlank { "overview" }
        val out = JSONObject()
        fun agents() = JSONObject().apply {
            put("enabled", JSONArray(vm.enabledAgents.value.map { it.name.lowercase() }))
            put("new_chat_agent", vm.newChatAgent.value.name.lowercase())
        }
        fun claude() = JSONObject().apply {
            val st = vm.claudeAccount.status.value
            put("status", vm.claudeAccount.state.value.label)
            if (st != null) { put("installed", st.installed); st.version?.let { put("version", it) } }
            put("models", JSONArray(vm.claudeBackend.availableModels.value.take(12).map { it.displayName.ifBlank { it.id } }))
            put("default_permission_mode", vm.claudePrefs.cachedDefaultMode())
            vm.claudeAccount.usage.value?.subscription_type?.let { put("plan", it) }
        }
        suspend fun agy(): JSONObject = JSONObject().apply {
            val a = vm.agyBackend.agyAuthInfo.value
            put("signed_in", a.isLoggedIn)
            if (a.email.isNotBlank()) put("account", a.email)
            if (a.userTier.isNotBlank()) put("tier", a.userTier)
            put("hub", if (vm.systemConnectionState.value.isHubOnline) "online" else "offline")
            put("selected_model", vm.agyBackend.selectedModelId.value)
            runCatching { put("command_auto_run", vm.commandAutoExecutionPolicy.first().removePrefix("CASCADE_COMMANDS_AUTO_EXECUTION_").lowercase()) }
            runCatching { put("command_sandbox", vm.commandSandboxEnabled.first()) }
        }
        when (area) {
            "agents" -> out.put("agents", agents())
            "claude" -> out.put("claude_code", claude())
            "antigravity", "agy" -> out.put("antigravity", agy())
            "mcp" -> {
                runCatching { vm.claudeConfig.loadMcp(null) }
                runCatching { vm.loadMcpServers() }
                delay(2500)
                if (AgentKind.CLAUDE in vm.enabledAgents.value) out.put("claude_code_mcp", JSONArray().apply {
                    vm.claudeConfig.mcpServers.value.forEach { s -> put(JSONObject().put("name", s.name).put("status", s.status).apply { s.error?.let { put("error", it.take(120)) } }) }
                })
                if (AgentKind.AGY in vm.enabledAgents.value) out.put("antigravity_mcp", JSONArray().apply {
                    vm.mcpServers.value.forEach { s -> put(JSONObject().put("name", s.name).put("status", s.status.removePrefix("MCP_SERVER_STATUS_").lowercase()).put("enabled", s.isEnabled).put("tools", s.tools.size)) }
                })
                out.put("where", "Claude Code: Settings → Claude Code → MCP. Antigravity: Settings → MCP Servers.")
            }
            "jarvis" -> out.put("jarvis", JSONObject().apply { settings.filter { it.own || it.readOnly }.forEach { put(it.key, it.get() ?: JSONObject.NULL) } })
            "appearance" -> out.put("appearance", JSONObject().apply { settings.filter { !it.own && !it.readOnly }.forEach { put(it.key, it.get() ?: JSONObject.NULL) } })
            "projects" -> out.put("projects", JSONObject().apply {
                put("active", IdeDaemonManager.activeProject.value?.name ?: JSONObject.NULL)
                put("list", JSONArray(projects().take(15).map { it.name }))
            })
            else -> {
                out.put("agents", agents())
                if (AgentKind.CLAUDE in vm.enabledAgents.value) out.put("claude_code", claude())
                if (AgentKind.AGY in vm.enabledAgents.value) out.put("antigravity", agy())
                out.put("jarvis", JSONObject().put("agent", JarvisPreferences.agent.value.lowercase()).put("model", JarvisPreferences.modelId.value.ifBlank { "default" })
                    .put("permission_policy", JarvisPreferences.permissionPolicy.value).put("auto_send", JarvisPreferences.autoSend.value)
                    .put("trigger", if (JarvisPreferences.hotword.value == "phrase") "wake phrase \"${JarvisPreferences.wakePhrase.value}\"" else "button")
                    .put("hands_free", JarvisPreferences.handsFree.value).put("app_settings_allowed", JarvisPreferences.allowSettingChanges.value))
                out.put("theme", vm.themeMode.value)
            }
        }
        return json(out)
    }

    private fun openSettings(args: JSONObject): JSONObject {
        val want = args.optString("section").trim().lowercase().replace(' ', '_')
        val all = ai.antigem.ui.settings.navigation.jarvisSettingsPages()
        val exact = ai.antigem.ui.settings.SettingsSection.entries.firstOrNull { it.name.equals(want, true) }
        fun unavailable() = error(ai.antigem.i18n.L.settings.targets.unknown(want,
            all.filter { it != ai.antigem.ui.settings.SettingsSection.MAIN }.joinToString { it.name.lowercase() }))
        val alias = when (want) {
            "theme", "dark_mode" -> ai.antigem.ui.settings.SettingsSection.THEMES
            "font" -> ai.antigem.ui.settings.SettingsSection.APPEARANCE
            "voice", "hands_free" -> ai.antigem.ui.settings.SettingsSection.JARVIS
            "plugins" -> ai.antigem.ui.settings.SettingsSection.WEBVIEW_EXTENSIONS
            "permissions", "approvals" -> ai.antigem.ui.settings.SettingsSection.COMMANDS
            "server", "remote" -> ai.antigem.ui.settings.SettingsSection.SERVERS
            else -> null
        }
        val s = exact ?: alias
            ?: all.firstOrNull { it.title.lowercase().contains(want.replace('_', ' ')) }
            ?: all.firstOrNull { it.name.lowercase().contains(want) || want.contains(it.name.lowercase()) }
            ?: return unavailable()
        if (s !in all && (exact == null || s !in ai.antigem.ui.settings.navigation.jarvisSettingsPages(includeDefaults = true)))
            return unavailable()
        JarvisController.requestSettings(s.name)
        return text(ai.antigem.i18n.L.settings.targets.opened(s.title))
    }

    private fun windowJson(usedFraction: Double, resetMs: Long?, label: String): JSONObject = JSONObject().apply {
        val used = (usedFraction * 100).coerceIn(0.0, 100.0)
        put("window", label)
        put("percent_used", Math.round(used).toInt())
        put("percent_left", Math.round(100 - used).toInt())
        if (resetMs != null) { put("resets_in", inText(resetMs)); put("resets_at_epoch_ms", resetMs) }
    }

    private suspend fun getUsage(args: JSONObject): JSONObject {
        val which = args.optString("agent", "all").lowercase()
        val refresh = args.optBoolean("refresh", true)
        val out = JSONObject()
        if (which == "all" || which == "claude") {
            if (refresh) {
                val before = vm.claudeAccount.usageUpdatedAt.value
                vm.claudeAccount.refreshUsage(force = true)
                withTimeoutOrNull(5000) { while (vm.claudeAccount.usageUpdatedAt.value == before && vm.claudeAccount.usageError.value == null) delay(200) }
            }
            val usage = vm.claudeAccount.usage.value
            val live = vm.claudeBackend.rateLimits.value
            fun win(key: String, label: String): JSONObject? {
                live[key]?.let { return windowJson(it.utilization, it.resetsAt?.times(1000), label) }
                val c = if (key == "five_hour") usage?.rate_limits?.five_hour else usage?.rate_limits?.seven_day
                return c?.let { windowJson((it.utilization ?: 0.0) / 100.0, parseIso(it.resets_at), label) }
            }
            out.put("claude", JSONObject().apply {
                usage?.subscription_type?.let { put("plan", it) }
                put("five_hour", win("five_hour", "5-hour") ?: JSONObject.NULL)
                put("seven_day", win("seven_day", "7-day") ?: JSONObject.NULL)
                vm.claudeAccount.usageError.value?.let { put("note", it) }
                if (vm.currentConversation.value?.agent == AgentKind.CLAUDE) {
                    vm.claudeBackend.contextUsage.value?.let { put("context_percent_used", Math.round(it.percentage).toInt()) }
                    put("session_cost_usd", vm.claudeBackend.sessionCost.value)
                }
            })
        }
        if (which == "all" || which == "agy") {
            if (refresh) {
                vm.agyBackend.refreshQuotas(force = true, showToastFeedback = false)
                delay(1500)
            }
            val groups = vm.agyBackend.quotaSummary.value?.groups.orEmpty()
            out.put("antigravity", JSONObject().apply {
                put("groups", JSONArray().apply {
                    groups.forEach { g ->
                        put(JSONObject().apply {
                            put("name", g.groupName.ifBlank { g.groupId })
                            g.fiveHour?.let { put("five_hour", JSONObject().put("percent_left", it.remainingPct).put("percent_used", it.usedPct).put("resets_in", it.countdown)) }
                            g.weekly?.let { put("seven_day", JSONObject().put("percent_left", it.remainingPct).put("percent_used", it.usedPct).put("resets_in", it.countdown)) }
                        })
                    }
                })
                if (groups.isEmpty()) put("note", "No quota information yet. Is Antigravity signed in and running?")
            })
        }
        if ((which == "all" || which == "codex") && AgentKind.CODEX in vm.enabledAgents.value) {
            if (refresh) vm.codexBackend.refreshRateLimits()
            val limits = vm.codexBackend.rateLimits.value
            fun win(w: ai.antigem.data.agent.codex.CodexLimitWindow?): Any = w?.let {
                val mins = it.windowMinutes
                val label = when {
                    mins == null -> "limit"
                    mins >= 60 * 24 -> "${mins / (60 * 24)}-day"
                    mins >= 60 -> "${mins / 60}-hour"
                    else -> "$mins-minute"
                }
                windowJson(it.usedPercent / 100.0, it.resetsAt?.times(1000), label)
            } ?: JSONObject.NULL
            out.put("codex", JSONObject().apply {
                (limits?.plan ?: vm.codexBackend.account.value?.plan)?.let { put("plan", it) }
                put("primary", win(limits?.primary))
                put("secondary", win(limits?.secondary))
                if (limits == null) put("note", "No usage information yet. Is Codex signed in?")
            })
        }
        return json(out)
    }

    // ---------------- chats

    private fun listChats(args: JSONObject): JSONObject {
        val agent = args.optString("agent", "all").lowercase()
        val running = args.has("running") && args.optBoolean("running")
        val project = args.optString("project").lowercase()
        val query = args.optString("query").lowercase()
        val includeJarvis = args.optBoolean("include_jarvis")
        var list = vm.allConversations.value.filter { c ->
            (includeJarvis || !JarvisPreferences.isJarvisChat(c.id)) &&
                (agent == "all" || c.agent.name.lowercase() == agent) &&
                (!running || c.isRunning) &&
                (project.isEmpty() || c.workspaceUri.lowercase().contains(project)) &&
                (query.isEmpty() || c.title.lowercase().contains(query))
        }
        list = when (args.optString("sort", "updated_desc")) {
            "updated_asc" -> list.sortedBy { it.updatedAt }
            "created_desc" -> list.sortedByDescending { it.createdAt }
            "title_asc" -> list.sortedBy { it.title.lowercase() }
            else -> list.sortedByDescending { it.updatedAt }
        }
        return json(pagedJson("chats", list.map { convJson(it) }, args))
    }

    private fun roleName(m: ChatMessage) = when (m.role) { MessageRole.USER -> "user"; MessageRole.ASSISTANT -> "assistant"; else -> m.role.name.lowercase() }

    private fun cleanText(s: String, max: Int): String {
        // what was written, without the model's thinking, tool markers, error cards or hidden notes
        val collapsed = JarvisText.report(s)
        return if (collapsed.length > max) collapsed.take(max) + "…" else collapsed
    }

    private suspend fun getChat(args: JSONObject): JSONObject {
        val id = resolveId(args) ?: return error("No chat on screen. Give an id.")
        val c = vm.allConversations.value.find { it.id == id } ?: vm.currentConversation.value?.takeIf { it.id == id }
            ?: return error("No chat with that id.")
        // (the chat on screen only when all of it is loaded: a long chat opens on its newest part)
        val msgs = if (vm.currentConversation.value?.id == id && !vm.hasOlderMessages(id)) vm.messages.value else JarvisController.readChat(id)
        val pending = JarvisController.allPending().filter { it.chatId == id }
        return json(convJson(c).apply {
            put("message_count", msgs.size)
            put("waiting_permissions", JSONArray().apply { pending.forEach { put(JSONObject().put("key", it.key).put("what", it.summary).put("risk", it.risk.name.lowercase())) } })
            put("last_messages", JSONArray().apply {
                msgs.takeLast(3).forEach { put(JSONObject().put("role", roleName(it)).put("text", cleanText(it.content, 300))) }
            })
        })
    }

    private suspend fun readChat(args: JSONObject): JSONObject {
        val id = resolveId(args) ?: return error("No chat on screen. Give an id.")
        var msgs = if (vm.currentConversation.value?.id == id && !vm.hasOlderMessages(id)) vm.messages.value else JarvisController.readChat(id)
        val role = args.optString("role", "all")
        if (role != "all") msgs = msgs.filter { roleName(it) == role }
        msgs = msgs.filter { it.content.isNotBlank() || it.toolCalls.isNotEmpty() }
        if (msgs.isEmpty()) {
            return error(if (role != "all") "That chat has no $role messages." else
                "Nothing could be read from chat \"$id\". Check the id (jarvis_task_list or jarvis_list_chats give the full one); a chat that was just created may need a moment.")
        }
        val fromEnd = args.optBoolean("from_end", true)
        val ordered = if (fromEnd) msgs.reversed() else msgs
        val max = args.optInt("max_chars", 800).coerceIn(100, 30_000)
        val tools = args.optBoolean("include_tools")
        val items = ordered.map { m ->
            JSONObject().apply {
                put("role", roleName(m))
                val whole = JarvisText.report(m.content)
                put("text", if (whole.length > max) whole.take(max) + "…" else whole)
                if (whole.length > max) { put("chars", whole.length); put("cut", true) }
                if (tools && m.toolCalls.isNotEmpty()) put("tools", JSONArray().apply {
                    m.toolCalls.take(12).forEach { t -> put(JSONObject().put("name", t.name).put("command", t.command.take(160)).put("status", t.status)) }
                })
                put("time", ago(m.createdAt))
            }
        }
        return json(pagedJson("messages", items, args) { put("order", if (fromEnd) "newest_first" else "oldest_first"); put("chat_id", id) })
    }

    private suspend fun searchChats(args: JSONObject): JSONObject {
        val q = args.optString("query").lowercase().trim()
        if (q.isEmpty()) return error("query is empty")
        val all = vm.allConversations.value.filter { !JarvisPreferences.isJarvisChat(it.id) }.sortedByDescending { it.updatedAt }
        val hits = LinkedHashMap<String, JSONObject>()
        all.filter { it.title.lowercase().contains(q) }.forEach { hits[it.id] = convJson(it).put("matched", "title") }
        if (args.optBoolean("deep")) {
            for (c in all.take(12)) {
                if (c.id in hits) continue
                val found = runCatching { JarvisController.readChat(c.id).takeLast(60).firstOrNull { it.content.lowercase().contains(q) } }.getOrNull()
                if (found != null) hits[c.id] = convJson(c).put("matched", "content").put("snippet", cleanText(found.content, 200))
            }
        }
        return json(pagedJson("chats", hits.values.toList(), args))
    }

    private suspend fun newChat(args: JSONObject, caller: String): JSONObject {
        val agent = agentArg(args.optString("agent"))
        val message = args.optString("message").trim()
        if (message.isNotEmpty()) {
            return taskStart(JSONObject(args.toString()).put("goal", message).put("agent", agent.name.lowercase()), caller)
        }
        val projectArg = args.optString("project").trim()
        val project = if (projectArg.isBlank()) null else findProject(projectArg) ?: return error("No project matches \"$projectArg\". Use jarvis_ide_list_projects.")
        val model = args.optString("model").trim().takeIf { it.isNotEmpty() }?.let { findModel(it, modelsFor(agent))?.id ?: return error("No $agent model matches \"$it\".") }
        val effort = effortArg(args, agent, model).getOrElse { return error(it.message ?: "Unknown effort") }
        if (project != null) { IdeDaemonManager.setActiveProject(project); vm.onProjectChanged(project.path) }
        vm.startNewChat(agent)
        model?.let { vm.selectModel(it) }
        effort?.let { level ->
            when (agent) {
                AgentKind.CLAUDE -> vm.claudeBackend.setEffort(level)
                AgentKind.CODEX -> vm.codexBackend.selectEffort(level)
                AgentKind.DSH -> vm.dshBackend.selectEffort(level)
                else -> {}
            }
        }
        vm.requestViewMode("CHAT")
        return text("Started an empty ${agent.name.lowercase()} chat on screen.")
    }

    // ---------------- models

    /**
     * The "effort" argument checked against [agent]'s [modelId] (null = its default model): the level, null for none /
     * "default", or a failure telling the model what to do instead.
     */
    private fun effortArg(args: JSONObject, agent: AgentKind, modelId: String?): Result<String?> {
        val level = args.optString("effort").trim().lowercase()
        if (level.isEmpty() || level == "default") return Result.success(null)
        val levels = JarvisController.effortLevelsFor(agent, modelId).getOrElse { return Result.failure(it) }
        return if (level in levels) Result.success(level)
        else Result.failure(IllegalArgumentException("No effort \"$level\" for this ${agent.name.lowercase()} model. It supports: ${levels.joinToString()} (or default)."))
    }

    private suspend fun setEffort(args: JSONObject, caller: String): JSONObject {
        val raw = args.optString("level").trim().lowercase()
        val level = if (raw.isEmpty() || raw == "default") null else raw
        val chatId = args.optString("id").trim().let { JarvisTasks.find(it)?.id ?: it }
            .ifEmpty { vm.currentConversation.value?.id ?: return error("No chat on screen. Pass id to change another chat.") }
        if (chatId != caller) foreign(chatId, caller)?.let { return error(it) }
        val kind = JarvisController.agentOfChat(chatId)
        JarvisController.setChatEffort(chatId, kind, level)?.let { return error(it) }
        return text("Effort set to ${level ?: "default"}. It applies to the chat's next message.")
    }

    private fun modelsFor(agent: AgentKind): List<AiModel> = when (agent) {
        AgentKind.CLAUDE -> vm.claudeBackend.availableModels.value
        AgentKind.OPENCODE -> vm.openCodeBackend.availableModels.value
        AgentKind.CODEX -> vm.codexBackend.availableModels.value
        AgentKind.LOCAL -> vm.localBackend.availableModels.value
        AgentKind.DSH -> vm.dshBackend.availableModels.value
        AgentKind.AGY -> vm.agyBackend.enabledModels.value
    }

    private fun findModel(text: String, models: List<AiModel>): AiModel? {
        val t = text.lowercase().trim()
        models.firstOrNull { it.id.equals(text, true) || it.displayName.equals(text, true) }?.let { return it }
        val tokens = t.split(Regex("[\\s-_]+")).filter { it.isNotEmpty() }
        return models.firstOrNull { m -> val hay = (m.id + " " + m.displayName).lowercase(); tokens.all { hay.contains(it) } }
    }

    private fun listModels(args: JSONObject): JSONObject {
        val which = args.optString("agent", "").lowercase().ifBlank { vm.currentConversation.value?.agent?.name?.lowercase() ?: "all" }
        return json(JSONObject().apply {
            fun section(key: String, kind: AgentKind, selected: String) {
                put(key, JSONArray().apply {
                    modelsFor(kind).forEach { m -> put(JSONObject().put("id", m.id).put("name", m.displayName.ifBlank { m.id }).put("selected", m.id == selected)) }
                })
            }
            if (which == "all" || which == "claude") section("claude", AgentKind.CLAUDE, vm.claudeBackend.selectedModelId.value)
            if (which == "all" || which == "agy") section("antigravity", AgentKind.AGY, vm.agyBackend.selectedModelId.value)
            if ((which == "all" || which == "opencode") && AgentKind.OPENCODE in vm.enabledAgents.value) section("opencode", AgentKind.OPENCODE, vm.openCodeBackend.selectedModelId.value)
            if ((which == "all" || which == "codex") && AgentKind.CODEX in vm.enabledAgents.value) section("codex", AgentKind.CODEX, vm.codexBackend.selectedModelId.value)
            if ((which == "all" || which == "dsh") && AgentKind.DSH in vm.enabledAgents.value) section("dsh", AgentKind.DSH, vm.dshBackend.selectedModelId.value)
            put("jarvis_chat_model", JarvisPreferences.modelId.value.ifBlank { "default" })
        })
    }

    private suspend fun setModel(args: JSONObject, caller: String): JSONObject {
        val wanted = args.optString("model").trim()
        if (wanted.isEmpty()) return error("model is required")
        val chatId = args.optString("id").trim().let { JarvisTasks.find(it)?.id ?: it }
        if (chatId.isNotEmpty() && chatId != caller) foreign(chatId, caller)?.let { return error(it) }
        // a Jarvis text chat's "jarvis" model is its own
        if (caller != JarvisManagers.VOICE && args.optString("scope") == "jarvis" && chatId.isEmpty()) {
            val kind = JarvisDriver.agentOf(caller)
            val m = findModel(wanted, modelsFor(kind)) ?: return error("No ${kind.name.lowercase()} model matches \"$wanted\".")
            if (vm.currentConversation.value?.id == caller) vm.selectModel(m.id) else JarvisController.setChatModel(caller, kind, m.id)
            return text("This chat now uses ${m.displayName.ifBlank { m.id }} from its next message.")
        }
        if (chatId.isNotEmpty() && chatId != vm.currentConversation.value?.id) {
            val kind = JarvisController.agentOfChat(chatId)
            val m = findModel(wanted, modelsFor(kind)) ?: return error("No ${kind.name.lowercase()} model matches \"$wanted\".")
            JarvisController.setChatModel(chatId, kind, m.id)
            return text("Chat model set to ${m.displayName.ifBlank { m.id }}.")
        }
        if (args.optString("scope", "screen") == "jarvis") {
            val kind = JarvisPreferences.agentKind ?: return error("Jarvis has no agent yet (Settings → Jarvis → Agent).")
            val m = findModel(wanted, modelsFor(kind)) ?: return error("No ${kind.name.lowercase()} model matches \"$wanted\".")
            JarvisPreferences.modelId.set(m.id)
            if (kind == AgentKind.CLAUDE && JarvisPreferences.currentChatId.value.isNotBlank()) JarvisController.jarvisClaude.selectModel(m.id)
            if (kind == AgentKind.OPENCODE && JarvisPreferences.currentChatAgent.value == AgentKind.OPENCODE.name) JarvisController.jarvisOpenCode.selectModel(m.id)
            if (kind == AgentKind.CODEX && JarvisPreferences.currentChatAgent.value == AgentKind.CODEX.name) JarvisController.jarvisCodex.selectModel(m.id)
            if (kind == AgentKind.DSH && JarvisPreferences.currentChatAgent.value == AgentKind.DSH.name) JarvisController.jarvisDsh.selectModel(m.id)
            return text("The Jarvis chat now uses ${m.displayName.ifBlank { m.id }}.")
        }
        val conv = vm.currentConversation.value ?: return error("No chat on screen. Pass id to change another chat.")
        // the chat on screen may be another Jarvis chat or another Jarvis chat's task
        if (conv.id != caller) foreign(conv.id, caller)?.let { return error(it) }
        val m = findModel(wanted, modelsFor(conv.agent)) ?: return error("No ${conv.agent.name.lowercase()} model matches \"$wanted\".")
        vm.selectModel(m.id)
        return text("Model set to ${m.displayName.ifBlank { m.id }}.")
    }

    // ---------------- settings

    /** One setting Jarvis can read (and maybe change). [own] = Jarvis' own option (always changeable). */
    private class Setting(
        val key: String,
        val about: String,
        val values: String,
        val own: Boolean,
        val readOnly: Boolean = false,
        val get: suspend () -> Any?,
        val set: (suspend (String) -> String?)? = null
    )

    private fun parseBool(v: String): Boolean? = when (v.trim().lowercase()) {
        "true", "on", "yes", "1", "enable", "enabled" -> true
        "false", "off", "no", "0", "disable", "disabled" -> false
        else -> null
    }

    private fun bool(key: String, about: String, own: Boolean, get: () -> Boolean, set: (Boolean) -> Unit) =
        Setting(key, about, "true|false", own, get = { get() }, set = { v -> val b = parseBool(v); if (b == null) "Use true or false." else { set(b); null } })

    private fun choice(key: String, about: String, own: Boolean, choices: List<String>, get: () -> String, set: (String) -> Unit) =
        Setting(key, about, choices.joinToString("|"), own, get = { get() }, set = { v ->
            val c = choices.firstOrNull { it.equals(v.trim(), true) }
            if (c == null) "Use one of ${choices.joinToString()}." else { set(c); null }
        })

    private fun num(key: String, about: String, own: Boolean, range: ClosedFloatingPointRange<Float>, get: () -> Float, set: (Float) -> Unit) =
        Setting(key, about, "${range.start}-${range.endInclusive}", own, get = { get() }, set = { v ->
            val n = v.trim().removeSuffix("x").toFloatOrNull()
            if (n == null) "Not a number." else { set(n.coerceIn(range)); null }
        })

    private fun int(key: String, about: String, own: Boolean, range: IntRange, get: () -> Int, set: (Int) -> Unit) =
        Setting(key, about, "${range.first}-${range.last}", own, get = { get() }, set = { v ->
            val n = v.trim().toFloatOrNull()
            if (n == null) "Not a number." else { set(n.toInt().coerceIn(range)); null }
        })

    private fun textS(key: String, about: String, own: Boolean, get: () -> String, set: (String) -> Unit) =
        Setting(key, about, "text", own, get = { get() }, set = { v -> if (v.isBlank()) "The value is empty." else { set(v.trim()); null } })

    private fun ro(key: String, about: String, get: () -> Any?) = Setting(key, about, "read-only", own = true, readOnly = true, get = { get() })

    private val P = JarvisPreferences

    // ---- Settings search (Settings → search): a result shows the value, a true/false one is a switch there

    /** [key] is a true/false setting (search shows a switch); false for others and unknown keys. */
    internal fun searchIsSwitch(key: String): Boolean = settings.firstOrNull { it.key == key }?.let { it.values == "true|false" && !it.readOnly } == true

    /** [key]'s value now, null when unknown or unreadable. */
    internal suspend fun searchValue(key: String): Any? =
        settings.firstOrNull { it.key == key }?.let { s -> runCatching { s.get() }.getOrNull() }

    /** The user changed [key] from a search result (no Jarvis permission involved). Null = done, else the problem. */
    internal suspend fun searchSet(key: String, value: String): String? =
        settings.firstOrNull { it.key == key }?.set?.let { set -> runCatching { set(value) }.getOrElse { it.message ?: "failed" } } ?: "read-only"

    private val settings: List<Setting> by lazy {
        listOf(
            // ---- app (only when the user allowed it)
            choice("theme_mode", "Light, dark or follow the system", false, listOf("LIGHT", "DARK", "SYSTEM"), { vm.themeMode.value }, { vm.setThemeMode(it) }),
            Setting("theme", "Eta light or dark. Use theme_mode to follow the system.",
                "eta_light|eta_dark", false,
                get = { ai.antigem.theme.ThemeManager.current.let { "${it.id} (${it.name}, ${if (it.dark) "dark" else "light"})" } },
                set = { v ->
                    val t = ai.antigem.theme.ThemeManager.find(v)
                    if (t != null) { ai.antigem.theme.ThemeManager.select(t); null }
                    else "No theme \"$v\". Themes: ${ai.antigem.theme.ThemeManager.all().joinToString { "${it.name} (${it.id})" }}"
                }),
            Setting("app_language", "The app's language by id or name (en = English). Translating: the language_mcp tools.",
                "en|or a language's id or name", false,
                get = { ai.antigem.i18n.LanguageManager.load(ai.antigem.i18n.LanguageManager.currentId)?.let { "${it.id} (${it.name})" } },
                set = { v ->
                    val lang = ai.antigem.i18n.LanguageManager.find(v)
                    if (lang != null && ai.antigem.i18n.LanguageManager.apply(lang.id)) null
                    else "No language \"$v\". Languages: " + ai.antigem.i18n.LanguageManager.refreshList().joinToString { "${it.name} (${it.id})" }
                }),
            Setting("chat_font_scale", "Chat text size", "0.8-1.6", false, get = { vm.chatFontScale.first() }, set = { v ->
                val n = v.trim().removeSuffix("x").toFloatOrNull()
                if (n == null) "Not a number." else { vm.setChatFontScale(n.coerceIn(0.8f, 1.6f)); null }
            }),
            bool("group_chats_by_workspace", "Group the chat list by project", false, { vm.groupChatsByWorkspace.value }, { vm.setGroupChatsByWorkspace(it) }),
            bool("group_agent_steps", "Fold runs of agent thinking and tool calls into one progress pill (off: every step is its own tile)", false, { vm.groupAgentSteps.value }, { vm.setGroupAgentSteps(it) }),
            int("group_steps_min", "With group_agent_steps on: fold a run of agent thinking and tool calls once it has at least this many steps (0 or 1 folds even a single step)", false, 0..10, { vm.groupStepsMin.value }, { vm.setGroupStepsMin(it) }),
            bool("show_message_stats", "Token, cache and time stats under each reply", false, { vm.showMessageStats.value }, { vm.setShowMessageStats(it) }),
            bool("floating_bubble", "Floating chat bubble over other apps", false, { vm.isFloatingBubbleEnabled.value }, { vm.setFloatingBubbleEnabled(it) }),
            bool("vibrate_when_chat_done", "A light buzz when a chat finishes", false, { ChatCompletionMonitor.vibrate.value }, { ChatCompletionMonitor.setVibrate(it) }),
            Setting("new_chat_agent", "Agent of new chats", "claude|agy|opencode|codex|dsh", false, get = { vm.newChatAgent.value.name.lowercase() }, set = { v ->
                val a = when (v.trim().lowercase()) { "claude" -> AgentKind.CLAUDE; "agy", "antigravity" -> AgentKind.AGY; "opencode" -> AgentKind.OPENCODE; "codex" -> AgentKind.CODEX; "dsh" -> AgentKind.DSH; else -> null }
                when {
                    a == null -> "Use claude, agy, opencode, codex or dsh."
                    a !in vm.enabledAgents.value -> "That agent is turned off (Settings → Agents)."
                    else -> { vm.setNewChatAgent(a); null }
                }
            }),
            // ---- Jarvis' own options (always allowed)
            bool("jarvis_quiet_mode", "Show answers instead of speaking them", true, { P.quietMode.value }, { P.quietMode.set(it) }),
            num("jarvis_voice_speed", "Speaking speed", true, 0.5f..2f, { P.ttsRate.value }, { P.ttsRate.set(it) }),
            num("jarvis_voice_pitch", "Voice pitch", true, 0.5f..2f, { P.ttsPitch.value }, { P.ttsPitch.set(it) }),
            choice("jarvis_voice_engine", "Voice engine (set up online services first in Voice output)", true, VoiceProvider.entries.map { it.id }, { P.voices.current.value.provider.id }, { P.voices.select(VoiceProvider.fromId(it)) }),
            choice("chat_voice_engine", "Read Aloud voice engine for chat replies (android, neutts, etc.)", false, VoiceProvider.entries.map { it.id },
                { ai.antigem.data.audio.speech.VoiceProfiles.chat(vm.getApplication()).current.value.provider.id },
                { ai.antigem.data.audio.speech.VoiceProfiles.chat(vm.getApplication()).select(VoiceProvider.fromId(it)) }),
            choice("jarvis_stt_engine", "Jarvis speech recognition engine: auto, tinyasr (offline zero-beep), claude, agy, or android", true,
                listOf("auto", "tinyasr", "claude", "agy", "android"), { P.sttEngine.value }, { P.sttEngine.set(it) }),
            textS("jarvis_stt_language", "Speech recognition language tag (e.g. en, hi, en-IN, hi-IN)", true,
                { P.sttLanguage.value }, { P.sttLanguage.set(it.trim()) }),
            choice("tinyasr_mode", "Offline TinyASR mode (also syncs Jarvis STT): android, tiny_en, tiny_hi, or auto", true,
                ai.antigem.data.pro.TinyAsrEngine.Mode.entries.map { it.id },
                { ai.antigem.data.pro.TinyAsrEngine.mode.value.id },
                { id ->
                    val m = ai.antigem.data.pro.TinyAsrEngine.Mode.entries.first { it.id == id }
                    ai.antigem.data.pro.TinyAsrEngine.setMode(vm.getApplication(), m)
                    when (m) {
                        ai.antigem.data.pro.TinyAsrEngine.Mode.TINY_EN,
                        ai.antigem.data.pro.TinyAsrEngine.Mode.TINY_HI -> P.sttEngine.set("tinyasr")
                        ai.antigem.data.pro.TinyAsrEngine.Mode.ANDROID -> P.sttEngine.set("android")
                        ai.antigem.data.pro.TinyAsrEngine.Mode.AUTO_FALLBACK -> P.sttEngine.set("auto")
                    }
                }),
            bool("pro_hindi_labels", "Show Hindi labels inside AntiGem Pro Control Hub", false,
                { ai.antigem.data.pro.ProHindiLabels.hindi.value },
                { ai.antigem.data.pro.ProHindiLabels.setHindi(vm.getApplication(), it) }),
            bool("quota_auto_switch", "Auto-switch coding agent on quota limit", false,
                { ai.antigem.data.pro.QuotaWatcher.autoSwitch.value },
                { ai.antigem.data.pro.QuotaWatcher.setAutoSwitch(vm.getApplication(), it) }),
            bool("jarvis_speak_progress", "Say short progress lines during long work", true, { P.speakProgress.value }, { P.speakProgress.set(it) }),
            bool("jarvis_auto_send", "Send by itself when the user pauses (off: only a send phrase, Send or the headset button sends)", true, { P.autoSend.value }, { P.autoSend.set(it) }),
            choice("jarvis_auto_send_style", "With auto send: smart pause (longer when unfinished) or a fixed pause", true, listOf("smart", "pause"), { if (P.sendMode.value == "pause") "pause" else "smart" }, { P.sendMode.set(it) }),
            num("jarvis_pause_seconds", "Pause that ends a sentence (auto send)", true, 0.6f..4f, { P.silenceMs.value / 1000f }, { P.silenceMs.set((it * 1000).toInt()) }),
            choice("jarvis_answer_send", "Answers to Jarvis' own questions: sent like everything else (same) or after a pause even with manual send (auto)", true, listOf("same", "auto"), { P.answerSend.value }, { P.answerSend.set(it) }),
            bool("jarvis_send_phrases_on", "Ending with a send phrase sends at once", true, { P.sendPhrasesOn.value }, { P.sendPhrasesOn.set(it) }),
            textS("jarvis_send_phrases", "Send phrases, separated by | (replaces the whole list; read it first and keep what the user did not ask to remove)", true,
                { JarvisPhrases.parse(P.sendPhrases.value).joinToString(" | ") }, { P.sendPhrases.set(JarvisPhrases.format(JarvisPhrases.parse(it))) }),
            bool("jarvis_cancel_phrases_on", "Ending with a cancel phrase throws the message away", true, { P.cancelPhrasesOn.value }, { P.cancelPhrasesOn.set(it) }),
            textS("jarvis_cancel_phrases", "Cancel phrases, separated by | (replaces the whole list; read it first and keep what the user did not ask to remove)", true,
                { JarvisPhrases.parse(P.cancelPhrases.value).joinToString(" | ") }, { P.cancelPhrases.set(JarvisPhrases.format(JarvisPhrases.parse(it))) }),
            *listOf(
                Triple("jarvis_shortcut_stop", "Voice shortcut phrases that stop everything", P.cmdStop),
                Triple("jarvis_shortcut_bye", "Voice shortcut phrases that end the conversation", P.cmdBye),
                Triple("jarvis_shortcut_repeat", "Voice shortcut phrases that repeat the last answer", P.cmdRepeat),
                Triple("jarvis_shortcut_slower", "Voice shortcut phrases that make Jarvis speak slower", P.cmdSlower),
                Triple("jarvis_shortcut_faster", "Voice shortcut phrases that make Jarvis speak faster", P.cmdFaster),
                Triple("jarvis_shortcut_quiet_on", "Voice shortcut phrases that turn quiet mode on", P.cmdQuietOn),
                Triple("jarvis_shortcut_quiet_off", "Voice shortcut phrases that turn quiet mode off", P.cmdQuietOff),
                Triple("jarvis_shortcut_new_session", "Voice shortcut phrases that start a new session", P.cmdNewSession),
                Triple("jarvis_interrupt_phrases", "Phrases that, at the start of a message, interrupt Jarvis' running work (busy behavior smart)", P.interruptPhrases)
            ).map { (key, about, pref) ->
                textS(key, "$about, separated by | (empty = none; replaces the whole list: read it first)", true,
                    { JarvisPhrases.parse(pref.value).joinToString(" | ") }, { pref.set(JarvisPhrases.format(JarvisPhrases.parse(it))) })
            }.toTypedArray(),
            choice("jarvis_listen_after", "Open the mic after Jarvis speaks: auto (when it expects an answer), always, or never", true, listOf("auto", "always", "never"), { P.listenAfter.value }, { P.listenAfter.set(it) }),
            int("jarvis_follow_up_seconds", "How long the mic waits for a reply after Jarvis spoke (no word at all closes it)", true, 2..30, { P.followUpSeconds.value }, { P.followUpSeconds.set(it) }),
            Setting("jarvis_persona", "Whom Jarvis speaks as (grammatical gender for itself, e.g. Hindi kar rahi / kar raha hoon)", "female|male|neutral|unset", true,
                get = { P.persona.value.ifBlank { "unset" } },
                set = { v -> when (val x = v.trim().lowercase()) { "female", "male", "neutral" -> { P.persona.set(x); null }; "unset", "none", "" -> { P.persona.set(""); null }; else -> "Use female, male, neutral or unset." } }),
            int("jarvis_max_listen_seconds", "Longest single capture", true, 15..300, { P.maxListenSeconds.value }, { P.maxListenSeconds.set(it) }),
            choice("jarvis_side_talk", "Ignore what is said to other people", true, listOf("off", "smart", "strict"), { P.sideTalk.value }, { P.sideTalk.set(it) }),
            Setting("jarvis_trigger", "How Jarvis wakes: button only or wake phrase (needs hands-free)", "button|wake_phrase", true,
                get = { if (P.hotword.value == "phrase") "wake_phrase" else "button" },
                set = { v -> when (v.trim().lowercase()) { "button", "push" -> { P.hotword.set("push"); null }; "wake_phrase", "phrase", "wake" -> { P.hotword.set("phrase"); null }; else -> "Use button or wake_phrase." } }),
            textS("jarvis_wake_phrase", "Wake phrase(s), comma separated", true, { P.wakePhrase.value }, { P.wakePhrase.set(it.lowercase()) }),
            choice("jarvis_wake_match", "Whole phrase, or the name alone wakes Jarvis", true, listOf("phrase", "name"), { P.wakeMatch.value }, { P.wakeMatch.set(it) }),
            bool("jarvis_headset_button", "Headset button talks and stops (hands-free)", true, { P.headsetButton.value }, { P.headsetButton.set(it) }),
            // Jarvis may turn hands-free off, never on: only the user decides that the microphone listens with the screen off
            Setting("jarvis_hands_free", "Hands-free mode (mic service, works with the screen off). Jarvis can only turn it off; the user turns it on in Settings → Jarvis.",
                "true|false", true, get = { P.handsFree.value },
                set = { v -> when (parseBool(v)) {
                    true -> if (P.handsFree.value) null else "Only the user can turn hands-free on (Settings → Jarvis). Nothing was changed."
                    false -> { JarvisController.setHandsFree(false); null }
                    null -> "Use true or false."
                } }),
            choice("jarvis_busy_behavior", "Speaking while Jarvis works: wait (queue), interrupt, or only on the user's interrupt phrases (smart)", true, listOf("queue", "interrupt", "smart"), { P.busyBehavior.value }, { P.busyBehavior.set(it) }),
            choice("jarvis_keep_screen_on", "Keep the screen on", true, listOf("off", "active", "always"), { P.keepScreenOn.value }, { P.keepScreenOn.set(it) }),
            choice("jarvis_idle_orb", "Orb size while idle", true, listOf("tiny", "small", "normal", "hidden"), { P.orbSize.value }, { P.orbSize.set(it) }),
            choice("jarvis_orb_style", "Floating card or full screen while active", true, listOf("floating", "fullscreen"), { P.orbStyle.value }, { P.orbStyle.set(it) }),
            bool("jarvis_show_transcript", "Show what Jarvis heard and said", true, { P.showTranscript.value }, { P.showTranscript.set(it) }),
            bool("jarvis_show_activity", "Show what Jarvis is doing", true, { P.showActivity.value }, { P.showActivity.set(it) }),
            bool("jarvis_haptics", "Vibrate when listening starts", true, { P.haptics.value }, { P.haptics.set(it) }),
            bool("jarvis_earcons", "Tones when the mic opens and closes", true, { P.earcons.value }, { P.earcons.set(it) }),
            bool("jarvis_announce_done", "Say when any chat finishes", true, { P.announceDone.value }, { P.announceDone.set(it) }),
            bool("jarvis_announce_summary", "Also read the start of its reply", true, { P.announceSummary.value }, { P.announceSummary.set(it) }),
            bool("jarvis_announce_usage_low", "Warn when the 5-hour usage is almost gone", true, { P.announceUsageLow.value }, { P.announceUsageLow.set(it) }),
            choice("jarvis_event_routing", "Task news: Jarvis decides what to do, or just announces", true, listOf("model", "speak"), { P.eventRouting.value }, { P.eventRouting.set(it) }),
            int("jarvis_stall_minutes", "Report a task with no progress after this many minutes (0 = never)", true, 0..240, { P.stallMinutes.value }, { P.stallMinutes.set(it) }),
            int("jarvis_rotate_idle_minutes", "Fresh Jarvis chat after this many idle minutes (0 = never)", true, 0..1440, { P.rotateIdleMinutes.value }, { P.rotateIdleMinutes.set(it) }),
            int("jarvis_rotate_max_messages", "Fresh Jarvis chat after this many messages (0 = never)", true, 0..500, { P.rotateMaxMessages.value }, { P.rotateMaxMessages.set(it) }),
            bool("jarvis_context_in_prompt", "Send live context with every message", true, { P.contextInPrompt.value }, { P.contextInPrompt.set(it) }),
            Setting("jarvis_agent", "Agent that runs Jarvis", "claude|agy|opencode|codex|dsh", false,
                get = { P.agent.value.lowercase() },
                set = { v ->
                    val a = v.trim().lowercase()
                    if (a in setOf("claude", "agy", "opencode", "codex", "dsh")) { P.agent.set(a.uppercase()); null }
                    else "Use claude, agy, opencode, codex or dsh."
                }),
            textS("jarvis_model", "Model of the Jarvis chat (empty or default = agent default)", false,
                { P.modelId.value.ifBlank { "default" } },
                { v -> P.modelId.set(if (v.trim().equals("default", ignoreCase = true)) "" else v.trim()) }),
            textS("jarvis_about_user", "The user's own notes for Jarvis", true,
                { P.aboutUser.value },
                { P.aboutUser.set(it) }),
            // ---- security-gated (user-confirmed via jarvis_request_security_change or Settings → Jarvis)
            ro("jarvis_permission_policy", "Approval policy") { P.permissionPolicy.value },
            ro("jarvis_task_approvals", "Approvals inside tasks") { P.taskApprovals.value },
            ro("jarvis_allow_setting_changes", "Jarvis may change app settings") { P.allowSettingChanges.value }
        )
    }

    private suspend fun getSetting(args: JSONObject): JSONObject {
        val key = args.optString("key").trim().lowercase()
        if (key.isNotEmpty()) {
            val s = settings.firstOrNull { it.key == key } ?: return error("Unknown setting. Known: ${settings.joinToString { it.key }}")
            return text("${s.key} = ${s.get()} (${s.values}) — ${s.about}${if (!s.own && !JarvisPreferences.allowSettingChanges.value) "; changing it needs the user's permission" else ""}")
        }
        return json(JSONObject().apply {
            put("app_settings_changeable", JarvisPreferences.allowSettingChanges.value)
            put("settings", JSONArray().apply {
                settings.forEach { s -> put(JSONObject().put("key", s.key).put("value", s.get() ?: JSONObject.NULL).put("values", s.values).put("about", s.about)) }
            })
        })
    }

    private suspend fun setSetting(context: Context, args: JSONObject): JSONObject {
        val key = args.optString("key").trim().lowercase()
        val v = args.optString("value").trim()
        val s = settings.firstOrNull { it.key == key } ?: return error("Unknown setting. Known: ${settings.filter { !it.readOnly }.joinToString { it.key }}")
        val setter = s.set
        if (s.readOnly || setter == null) return error("$key can only be changed by the user in Settings → Jarvis. Offer to open it (jarvis_open_settings section=jarvis).")
        if (!s.own && !JarvisPreferences.allowSettingChanges.value &&
            !ai.antigem.data.pro.SettingsApprovalStore.hasActiveGrant(key)
        ) {
            return error("The user has not allowed Jarvis to change app settings. They can allow it in Settings → Jarvis → Approvals (\"Let Jarvis change app settings\"), or approve this key once via jarvis_request_security_change.")
        }
        val oldVal = s.get()?.toString()
        setter(v)?.let { return error("$key: $it") }
        val newVal = s.get()?.toString()
        SettingsAuditLog.record(context, key, oldVal, newVal, "jarvis_set_setting")
        return text("$key set to $newVal.")
    }

    private suspend fun listAllSettings(args: JSONObject): JSONObject {
        val onlyWritable = args.optBoolean("only_writable", false)
        val filter = args.optString("filter").trim().lowercase()
        val list = settings.filter { s ->
            (!onlyWritable || (!s.readOnly && s.set != null)) &&
                (filter.isEmpty() || s.key.contains(filter, true) || s.about.contains(filter, true))
        }
        return json(JSONObject().apply {
            put("app_settings_allowed", JarvisPreferences.allowSettingChanges.value)
            put("count", list.size)
            put("settings", JSONArray().apply {
                list.forEach { s ->
                    put(JSONObject()
                        .put("key", s.key)
                        .put("value", s.get() ?: JSONObject.NULL)
                        .put("values", s.values)
                        .put("own", s.own)
                        .put("read_only", s.readOnly || s.set == null)
                        .put("about", s.about))
                }
            })
        })
    }

    private suspend fun setSettingsBatch(context: Context, args: JSONObject): JSONObject {
        val changes = args.optJSONObject("changes") ?: return error("changes object is required")
        val updated = JSONArray()
        val failed = JSONArray()
        val keys = changes.keys()
        while (keys.hasNext()) {
            val rawKey = keys.next()
            val key = rawKey.trim().lowercase()
            val value = changes.optString(rawKey).trim()
            val s = settings.firstOrNull { it.key == key }
            if (s == null) {
                failed.put(JSONObject().put("key", key).put("error", "Unknown setting"))
                continue
            }
            val setter = s.set
            if (s.readOnly || setter == null) {
                failed.put(JSONObject().put("key", key).put("error", "Read-only; user must change in Settings → Jarvis"))
                continue
            }
            if (!s.own && !JarvisPreferences.allowSettingChanges.value &&
                !ai.antigem.data.pro.SettingsApprovalStore.hasActiveGrant(key)
            ) {
                failed.put(JSONObject().put("key", key).put("error", "App setting changes not allowed (enable in Settings → Jarvis → Approvals or request grant)"))
                continue
            }
            val oldVal = s.get()?.toString()
            val err = setter(value)
            if (err != null) {
                failed.put(JSONObject().put("key", key).put("error", err))
            } else {
                val newVal = s.get()?.toString()
                SettingsAuditLog.record(context, key, oldVal, newVal, "jarvis_set_settings_batch")
                updated.put(JSONObject().put("key", key).put("old", oldVal ?: JSONObject.NULL).put("value", newVal ?: JSONObject.NULL))
            }
        }
        return json(JSONObject().apply {
            put("updated_count", updated.length())
            put("failed_count", failed.length())
            put("updated", updated)
            put("failed", failed)
        })
    }

    private fun settingsHistory(context: Context, args: JSONObject): JSONObject {
        val limit = args.optInt("limit", 15).coerceIn(1, 50)
        val entries = SettingsAuditLog.list(context, limit)
        return json(JSONObject().apply {
            put("count", entries.size)
            put("entries", JSONArray().apply {
                entries.forEach { e ->
                    put(JSONObject()
                        .put("ts", e.ts)
                        .put("key", e.key)
                        .put("old", e.oldValue ?: JSONObject.NULL)
                        .put("new", e.newValue ?: JSONObject.NULL)
                        .put("source", e.source))
                }
            })
        })
    }

    private suspend fun rollbackSettings(context: Context, args: JSONObject): JSONObject {
        val count = args.optInt("count", 1).coerceIn(1, 20)
        val popped = SettingsAuditLog.popLast(context, count)
        if (popped.isEmpty()) return error("No recorded setting changes to roll back.")
        val restored = JSONArray()
        val failed = JSONArray()
        for (e in popped) {
            val s = settings.firstOrNull { it.key == e.key }
            val setter = s?.set
            val target = e.oldValue
            if (s == null || setter == null || target == null) {
                failed.put(JSONObject().put("key", e.key).put("error", "Cannot restore previous value"))
                continue
            }
            val err = setter(target)
            if (err != null) failed.put(JSONObject().put("key", e.key).put("error", err))
            else restored.put(JSONObject().put("key", e.key).put("restored_to", s.get() ?: target))
        }
        return json(JSONObject().apply {
            put("restored_count", restored.length())
            put("failed_count", failed.length())
            put("restored", restored)
            put("failed", failed)
        })
    }

    /** Public UI wrapper to undo the most recent Jarvis setting change. */
    suspend fun rollbackLastSettingsFromUi(context: Context): Result<String> = runCatching {
        val res = rollbackSettings(context, JSONObject().put("count", 1))
        if (res.optBoolean("isError", false)) {
            error(res.optJSONArray("content")?.optJSONObject(0)?.optString("text") ?: "Nothing to undo")
        }
        val text = res.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        val obj = runCatching { JSONObject(text) }.getOrNull()
        val first = obj?.optJSONArray("restored")?.optJSONObject(0)
        if (first != null) "Restored ${first.optString("key")} → ${first.optString("restored_to")}"
        else "Nothing restored"
    }

    /** Seamlessly hand off an active chat or task mid-flight to another agent with transcript, shared memory, RULES.md, and git delta. */
    private suspend fun handoffToAgent(args: JSONObject, caller: String): JSONObject {
        val targetAgent = when (args.optString("to_agent").trim().lowercase()) {
            "claude", "claude_code", "claudecode" -> AgentKind.CLAUDE
            "agy", "antigravity" -> AgentKind.AGY
            "opencode", "open_code" -> AgentKind.OPENCODE
            "codex", "openai" -> AgentKind.CODEX
            "dsh", "deepseek", "deepseek_harness" -> AgentKind.DSH
            else -> return error("Unknown to_agent. Use claude, agy, opencode, codex or dsh.")
        }
        val sourceId = resolveId(args) ?: return error("No active chat or task found to hand off. Pass id explicitly.")
        val sourceTask = JarvisTasks.find(sourceId)
        val sourceAgent = sourceTask?.agent ?: JarvisController.agentOfChat(sourceId)
        if (sourceAgent == targetAgent) {
            return error("Source is already running on ${targetAgent.name.lowercase()}. Pick a different to_agent.")
        }
        val stopSource = args.optBoolean("stop_source", true)
        val openNew = args.optBoolean("open", true)
        val reason = args.optString("reason").trim().ifEmpty { "mid-task agent switch" }
        val toModel = args.optString("to_model").trim().ifEmpty { null }
        val effort = args.optString("effort").trim().ifEmpty { null }
        val projectPath = sourceTask?.project?.takeIf { it.isNotBlank() } ?: IdeDaemonManager.activeProject.value?.path

        val transcript = runCatching {
            val msgs = JarvisController.readChat(sourceId)
            ai.antigem.data.teams.run.FreshChats.transcriptOf(msgs, maxChars = 10_000)
        }.getOrDefault("")

        if (stopSource) {
            runCatching { JarvisController.stopChat(sourceId) }
        }
        if (reason.contains("quota", ignoreCase = true) || reason.contains("429")) {
            ai.antigem.data.pro.QuotaWatcher.markExhausted(sourceAgent)
        }

        val gitSnapshot = withContext(Dispatchers.IO) {
            val dir = projectPath?.let { java.io.File(it) } ?: return@withContext ""
            if (!dir.isDirectory || !java.io.File(dir, ".git").exists()) return@withContext ""
            runCatching {
                val proc = ProcessBuilder("sh", "-c", "git status --short && echo '---' && git diff --stat")
                    .directory(dir)
                    .redirectErrorStream(true)
                    .start()
                val ok = proc.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
                if (!ok) { proc.destroyForcibly(); return@runCatching "" }
                proc.inputStream.bufferedReader().readText().trim().take(2_500)
            }.getOrDefault("")
        }

        val sharedMemory = ai.antigem.data.pro.SharedMemoryStore.buildContextSnippet(projectPath)
        val existingSession = ai.antigem.data.pro.SharedSessionStore.findByChat(sourceId)
        val title = sourceTask?.title?.takeIf { it.isNotBlank() }
            ?: existingSession?.title?.takeIf { it.isNotBlank() }
            ?: "Handoff from ${sourceAgent.name.lowercase()}"
        val originalGoal = sourceTask?.goal?.takeIf { it.isNotBlank() } ?: existingSession?.goal.orEmpty()

        val swarmToon = if (ai.antigem.data.pro.SwarmBoard.state.value.active) {
            ai.antigem.data.pro.SwarmBoard.toToonSummary(maxMessages = 6)
        } else ""
        val packet = ai.antigem.data.pro.HandoffPacketBuilder.build(
            ai.antigem.data.pro.HandoffPacketBuilder.HandoffInput(
                sourceAgent = sourceAgent,
                targetAgent = targetAgent,
                sourceChatId = sourceId,
                reason = reason,
                originalGoal = originalGoal,
                sharedMemory = sharedMemory,
                gitSnapshot = gitSnapshot,
                transcript = transcript,
                swarmToon = swarmToon
            )
        )
        val goal = packet.text
        ai.antigem.data.pro.TurnCheckpointStore.save(
            chatId = sourceId,
            agent = sourceAgent.name.lowercase(),
            summary = originalGoal.ifBlank { gitSnapshot.ifBlank { transcript.takeLast(600) } }
        )
        ai.antigem.data.ipc.ProEventBus.publish(
            "handoff.compact",
            "${sourceAgent.name.lowercase()}->${targetAgent.name.lowercase()}|saved=${packet.savedPercent}%|chars=${packet.compactChars}",
            caller
        )

        val newTask = JarvisTasks.start(
            agent = targetAgent,
            goal = goal,
            title = title.take(55),
            modelId = toModel,
            projectPath = projectPath,
            owner = caller,
            team = sourceTask?.team.orEmpty(),
            effort = effort
        )
        val shared = ai.antigem.data.pro.SharedSessionStore.linkHandoff(
            sourceChatId = sourceId,
            sourceAgent = sourceAgent,
            targetChatId = newTask.id,
            targetAgent = targetAgent,
            title = title,
            projectPath = projectPath,
            goal = originalGoal,
            reason = reason,
            checkpoint = gitSnapshot.ifBlank { transcript.takeLast(1_500) }
        )
        if (openNew) {
            withContext(Dispatchers.Main) {
                JarvisController.vm.selectConversation(newTask.id, targetAgent)
                JarvisController.vm.requestViewMode("CHAT")
            }
        }
        return json(JSONObject().apply {
            put("shared_session_id", shared.id)
            put("linked_runs", shared.runs.size)
            put("from_id", sourceId)
            put("from_agent", sourceAgent.name.lowercase())
            put("to_id", newTask.id)
            put("to_agent", targetAgent.name.lowercase())
            put("project", projectPath ?: JSONObject.NULL)
            put("stopped_source", stopSource)
            put("has_git_snapshot", gitSnapshot.isNotBlank())
            put("has_shared_memory", sharedMemory.isNotBlank())
            put("transcript_chars", transcript.length)
            val releasedLeases = ai.antigem.data.ipc.FileLeaseManager.releaseOwner(sourceId) +
                ai.antigem.data.ipc.FileLeaseManager.releaseOwner(sourceAgent.name.lowercase())
            put("released_leases", releasedLeases)
            ai.antigem.data.ipc.ProEventBus.publish(
                topic = "session.handoff",
                payload = "${sourceAgent.name.lowercase()} -> ${targetAgent.name.lowercase()} (${shared.id}) reason=$reason",
                source = caller
            )
        })
    }

    private fun sessionList(args: JSONObject): JSONObject {
        val list = ai.antigem.data.pro.SharedSessionStore.listRecent(args.optInt("limit", 15))
        return json(JSONObject().apply {
            put("count", list.size)
            put("sessions", JSONArray().apply {
                list.forEach { s ->
                    put(JSONObject()
                        .put("id", s.id)
                        .put("title", s.title)
                        .put("project", s.projectPath ?: JSONObject.NULL)
                        .put("current_agent", s.currentRun?.agent?.name?.lowercase() ?: JSONObject.NULL)
                        .put("current_chat_id", s.currentRun?.chatId ?: JSONObject.NULL)
                        .put("runs", JSONArray(s.runs.map { "${it.agent.name.lowercase()}:${it.chatId}" })))
                }
            })
        })
    }

    private suspend fun sessionAttach(args: JSONObject, caller: String): JSONObject {
        val sid = args.optString("session_id").trim()
        val session = ai.antigem.data.pro.SharedSessionStore.findById(sid)
            ?: return error("Unknown shared session_id: $sid")
        val latest = session.currentRun ?: return error("Session $sid has no linked runs yet.")
        val handoffArgs = JSONObject()
            .put("id", latest.chatId)
            .put("to_agent", args.optString("to_agent"))
            .put("reason", args.optString("reason", "session_attach"))
            .put("stop_source", false)
            .put("open", true)
        return handoffToAgent(handoffArgs, caller)
    }

    private fun memoryPut(args: JSONObject, caller: String): JSONObject {
        val item = ai.antigem.data.pro.SharedMemoryStore.put(
            key = args.optString("key"),
            content = args.optString("content"),
            scope = args.optString("scope", "global"),
            pinned = args.optBoolean("pinned", false),
            sourceAgent = caller
        )
        return json(JSONObject()
            .put("id", item.id)
            .put("key", item.key)
            .put("scope", item.scope)
            .put("pinned", item.pinned))
    }

    private fun memorySearch(args: JSONObject): JSONObject {
        val hits = ai.antigem.data.pro.SharedMemoryStore.search(
            query = args.optString("query"),
            scope = args.optString("scope").ifBlank { null },
            limit = args.optInt("limit", 12)
        )
        return json(JSONObject().apply {
            put("count", hits.size)
            put("items", JSONArray().apply {
                hits.forEach { m ->
                    put(JSONObject()
                        .put("id", m.id)
                        .put("key", m.key)
                        .put("content", m.content)
                        .put("scope", m.scope)
                        .put("pinned", m.pinned)
                        .put("source", m.sourceAgent))
                }
            })
        })
    }

    private fun quotaStatus(): JSONObject {
        val order = ai.antigem.data.pro.QuotaWatcher.fallbackOrder.value
        return json(JSONObject().apply {
            put("auto_switch", ai.antigem.data.pro.QuotaWatcher.autoSwitch.value)
            put("fallback_order", JSONArray(order.map { it.name.lowercase() }))
            put("agents", JSONArray().apply {
                order.forEach { kind ->
                    val cd = ai.antigem.data.pro.QuotaWatcher.remainingCooldownSeconds(kind)
                    put(JSONObject()
                        .put("agent", kind.name.lowercase())
                        .put("available", cd == 0L)
                        .put("cooldown_seconds", cd))
                }
            })
        })
    }

    private fun setFallbackOrder(context: Context, args: JSONObject): JSONObject {
        val arr = args.optJSONArray("order")
        if (arr != null && arr.length() > 0) {
            val parsed = (0 until arr.length()).mapNotNull { i ->
                when (arr.optString(i).trim().lowercase()) {
                    "claude", "claude_code" -> AgentKind.CLAUDE
                    "agy", "antigravity" -> AgentKind.AGY
                    "opencode", "open_code" -> AgentKind.OPENCODE
                    "codex", "openai" -> AgentKind.CODEX
                    "dsh", "deepseek" -> AgentKind.DSH
                    else -> null
                }
            }
            if (parsed.isNotEmpty()) ai.antigem.data.pro.QuotaWatcher.setFallbackOrder(context, parsed)
        }
        if (args.has("auto_switch")) {
            ai.antigem.data.pro.QuotaWatcher.setAutoSwitch(context, args.optBoolean("auto_switch"))
        }
        return quotaStatus()
    }

    private suspend fun requestSecurityChange(context: Context, args: JSONObject): JSONObject {
        val key = args.optString("key").trim().lowercase()
        val value = args.optString("value").trim()
        val scope = args.optString("scope", "24h").trim().lowercase()
        val reason = args.optString("reason").trim().ifEmpty { "Requested by agent" }
        val allowed = ai.antigem.data.pro.SecurityGatekeeper.checkOrAsk(
            context = context,
            grantKey = key,
            proposedValue = value,
            title = "Approve security setting change?",
            message = "Setting: $key\nNew value: $value\nScope: $scope\nReason: $reason",
            scope = scope,
            reason = reason
        )
        if (!allowed) {
            return error("User declined security setting change: $key -> $value")
        }
        when (key) {
            "allow_setting_changes", "jarvis_allow_setting_changes" -> {
                val enabled = value.equals("true", true) || value == "1" || value.equals("on", true)
                val oldVal = JarvisPreferences.allowSettingChanges.value.toString()
                JarvisPreferences.allowSettingChanges.set(enabled)
                SettingsAuditLog.record(context, key, oldVal, enabled.toString(), "security_approved:$scope")
                ai.antigem.data.pro.SettingsApprovalStore.recordGrant(context, key, enabled.toString(), scope, reason)
                return text("Approved ($scope): $key set to $enabled.")
            }
            "auto_switch_on_quota" -> {
                val enabled = value.equals("true", true) || value == "1" || value.equals("on", true)
                val oldVal = ai.antigem.data.pro.QuotaWatcher.autoSwitch.value.toString()
                ai.antigem.data.pro.QuotaWatcher.setAutoSwitch(context, enabled)
                SettingsAuditLog.record(context, key, oldVal, enabled.toString(), "security_approved:$scope")
                ai.antigem.data.pro.SettingsApprovalStore.recordGrant(context, key, enabled.toString(), scope, reason)
                return text("Approved ($scope): $key set to $enabled.")
            }
            else -> {
                val s = settings.firstOrNull { it.key == key }
                    ?: return error("Unknown security setting '$key'. Supported: allow_setting_changes, auto_switch_on_quota, or any writable setting key.")
                val setter = s.set ?: return error("$key cannot be modified programmatically.")
                val oldVal = s.get()?.toString()
                setter(value)?.let { return error("$key: $it") }
                val newVal = s.get()?.toString()
                SettingsAuditLog.record(context, key, oldVal, newVal, "security_approved:$scope")
                ai.antigem.data.pro.SettingsApprovalStore.recordGrant(context, key, newVal ?: value, scope, reason)
                return text("Approved ($scope): $key set to $newVal.")
            }
        }
    }

    private suspend fun applyProfile(context: Context, args: JSONObject): JSONObject {
        val name = args.optString("profile").trim()
        val profile = ai.antigem.data.pro.SettingsProfiles.find(name)
            ?: return error("Unknown profile '$name'. Available: ${ai.antigem.data.pro.SettingsProfiles.builtIn.joinToString { it.id }}")
        val batchArgs = JSONObject().put("changes", ai.antigem.data.pro.SettingsProfiles.toChangesJson(profile))
        return setSettingsBatch(context, batchArgs)
    }

    /** Public UI wrapper to apply a built-in SettingsProfile through the audit-logged batch engine. */
    suspend fun applyProfileFromUi(context: Context, profileId: String): Result<String> = runCatching {
        val profile: ai.antigem.data.pro.SettingsProfiles.Profile =
            ai.antigem.data.pro.SettingsProfiles.find(profileId) ?: throw IllegalArgumentException("Unknown profile")
        val res = setSettingsBatch(context, JSONObject().put("changes", ai.antigem.data.pro.SettingsProfiles.toChangesJson(profile)))
        val text = res.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        val count = runCatching { JSONObject(text).optInt("updated_count") }.getOrDefault(0)
        "Applied '${profile.name}' ($count setting(s))"
    }

    private suspend fun gitCheckpointSave(args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val projectPath = IdeDaemonManager.activeProject.value?.path
            ?: return@withContext error("No active project open in IDE.")
        val dir = java.io.File(projectPath)
        if (!dir.isDirectory || !java.io.File(dir, ".git").exists()) {
            return@withContext error("Active project is not a git repository: $projectPath")
        }
        val label = args.optString("label").trim().ifBlank { "checkpoint_${System.currentTimeMillis()}" }
            .replace(Regex("""[^A-Za-z0-9_\- .]"""), "")
        val out = runProjectShell(dir, "git stash push -u -m \"antipro: $label\" && git stash apply --index stash@{0}", 30)
        ai.antigem.data.ipc.ProEventBus.publish("git.checkpoint", label, "git")
        text(out.ifBlank { "Saved checkpoint: $label" })
    }

    private suspend fun gitCheckpointRollback(args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val projectPath = IdeDaemonManager.activeProject.value?.path
            ?: return@withContext error("No active project open in IDE.")
        val dir = java.io.File(projectPath)
        if (!dir.isDirectory || !java.io.File(dir, ".git").exists()) {
            return@withContext error("Active project is not a git repository: $projectPath")
        }
        val apply = args.optBoolean("apply", false)
        val cmd = if (apply) "git stash pop" else "git stash list -n 10"
        val out = runProjectShell(dir, cmd, 30)
        text(out.ifBlank { if (apply) "Restored latest checkpoint." else "No git checkpoints found." })
    }

    private suspend fun buildTestDigest(args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val cmd = args.optString("command").trim()
        if (cmd.isEmpty()) return@withContext error("command is required")
        val projectPath = IdeDaemonManager.activeProject.value?.path ?: "/tmp"
        val dir = java.io.File(projectPath)
        val timeoutSec = args.optInt("timeout_seconds", 120).coerceIn(5, 300)
        val proc = ProcessBuilder("sh", "-c", cmd)
            .directory(if (dir.isDirectory) dir else null)
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(timeoutSec.toLong(), java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return@withContext error("Command timed out after ${timeoutSec}s.")
        }
        val raw = proc.inputStream.bufferedReader().readText()
        val digest = ai.antigem.data.ipc.BuildDigest.digest(raw)
        val exitCode = proc.exitValue()
        ai.antigem.data.ipc.ProEventBus.publish(
            topic = if (exitCode == 0) "build.done" else "build.failed",
            payload = "$cmd (exit=$exitCode)",
            source = "digest"
        )
        val out = text("exit=$exitCode\n$digest")
        if (exitCode != 0) out.put("isError", true) else out
    }

    private fun diagnoseHealth(): JSONObject = json(JSONObject().apply {
        put("rust_core_loaded", ai.antigem.data.pro.AntiproRustCore.loaded)
        put("rust_core_version", ai.antigem.data.pro.AntiproRustCore.version())
        put("unix_ipc_running", ai.antigem.data.ipc.UnixIpcServer.isRunning())
        put("ipc_socket", ai.antigem.data.ipc.UnixIpcServer.socketPath)
        put("ipc_events_total", ai.antigem.data.ipc.ProEventBus.totalPublished())
        put("active_file_leases", ai.antigem.data.ipc.FileLeaseManager.list().size)
        put("accessibility_running", ai.antigem.data.automation.AndroidAutomation.isServiceRunning())
        put("shared_sessions_count", ai.antigem.data.pro.SharedSessionStore.listRecent(100).size)
        put("shared_memory_count", ai.antigem.data.pro.SharedMemoryStore.items.value.size)
        put("rules_chars", ai.antigem.data.pro.SharedMemoryStore.getRules().length)
        put("saved_macros_count", ai.antigem.data.automation.UiMacroStore.list().size)
        put("token_savings", ai.antigem.data.automation.TokenSavingsTracker.summaryText())
        put("quota_auto_switch", ai.antigem.data.pro.QuotaWatcher.autoSwitch.value)
        put("fallback_order", JSONArray(ai.antigem.data.pro.QuotaWatcher.fallbackOrder.value.map { it.name.lowercase() }))
    })

    private suspend fun swarmSpawnParallel(args: JSONObject, caller: String): JSONObject {
        val tasksArr = args.optJSONArray("tasks") ?: return error("tasks array is required")
        if (tasksArr.length() == 0) return error("tasks array is empty")
        val useWorktrees = args.optBoolean("use_worktrees", false)
        val baseProject = IdeDaemonManager.activeProject.value?.path
        val spawned = JSONArray()
        for (i in 0 until tasksArr.length().coerceAtMost(8)) {
            val spec = tasksArr.optJSONObject(i) ?: continue
            val agentName = spec.optString("agent").trim().lowercase()
            val kind = when (agentName) {
                "claude", "claude_code" -> AgentKind.CLAUDE
                "agy", "antigravity" -> AgentKind.AGY
                "opencode", "open_code" -> AgentKind.OPENCODE
                "codex", "openai" -> AgentKind.CODEX
                "dsh", "deepseek" -> AgentKind.DSH
                else -> ai.antigem.data.pro.QuotaWatcher.fallbackOrder.value.firstOrNull {
                    ai.antigem.data.pro.QuotaWatcher.isAvailable(it)
                } ?: AgentKind.OPENCODE
            }
            val goal = spec.optString("goal").trim()
            if (goal.isEmpty()) continue
            val title = spec.optString("title").trim().ifBlank { "Swarm ${i + 1} (${kind.name.lowercase()})" }
            var projectPath = baseProject
            val wtName = spec.optString("worktree").trim().ifBlank { "swarm_${i + 1}_${System.currentTimeMillis() % 10000}" }
            if (useWorktrees && !baseProject.isNullOrBlank()) {
                val (code, _) = withContext(Dispatchers.IO) {
                    ai.antigem.data.pro.WorktreeManager.create(java.io.File(baseProject), wtName)
                }
                if (code == 0) {
                    projectPath = java.io.File(baseProject, ".worktrees/${ai.antigem.data.pro.WorktreeManager.sanitizeName(wtName)}").absolutePath
                }
            }
            val t = JarvisTasks.start(
                agent = kind,
                goal = goal,
                title = title.take(55),
                modelId = null,
                projectPath = projectPath,
                owner = caller
            )
            spawned.put(JSONObject().put("id", t.id).put("agent", kind.name.lowercase()).put("title", t.title).put("project", projectPath ?: JSONObject.NULL))
        }
        ai.antigem.data.ipc.ProEventBus.publish("swarm.spawned", "${spawned.length()} task(s)", caller)
        return json(JSONObject().put("count", spawned.length()).put("tasks", spawned))
    }

    private suspend fun swarmCollectResults(args: JSONObject): JSONObject {
        val idsArr = args.optJSONArray("task_ids") ?: return error("task_ids array is required")
        val ids = (0 until idsArr.length()).mapNotNull { idsArr.optString(it).takeIf { s -> s.isNotBlank() } }.toSet()
        if (ids.isEmpty()) return error("task_ids is empty")
        val timeoutMs = args.optLong("timeout_ms", 60_000L).coerceIn(1_000L, 300_000L)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val pending = ids.filter { id ->
                val st = JarvisTasks.find(id)?.state
                st != null && st != JarvisTasks.State.DONE && st != JarvisTasks.State.FAILED
            }
            if (pending.isEmpty()) break
            val left = (deadline - System.currentTimeMillis()).coerceAtLeast(250L)
            ai.antigem.data.ipc.ProEventBus.awaitEvent(topicPrefix = "task.", timeoutMs = left)
        }
        val results = JSONArray()
        for (id in ids) {
            val t = JarvisTasks.find(id)
            results.put(
                JSONObject()
                    .put("id", id)
                    .put("agent", t?.agent?.name?.lowercase() ?: JSONObject.NULL)
                    .put("state", t?.state?.name ?: "UNKNOWN")
                    .put("note", t?.note ?: "")
                    .put("result_preview", (t?.result ?: "").take(1_200))
            )
        }
        return json(JSONObject().put("count", results.length()).put("results", results))
    }

    private fun runProjectShell(dir: java.io.File, cmd: String, timeoutSec: Int): String = runCatching {
        val proc = ProcessBuilder("sh", "-c", cmd)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        val ok = proc.waitFor(timeoutSec.toLong(), java.util.concurrent.TimeUnit.SECONDS)
        if (!ok) { proc.destroyForcibly(); return@runCatching "(timed out after ${timeoutSec}s)" }
        proc.inputStream.bufferedReader().readText().trim().take(4_000)
    }.getOrDefault("")

    /** Sync all installed skills across ~/.agents/skills and all 5 coding agent skill folders. */
    private suspend fun syncSharedSkills(context: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val overwriteOlder = args.optBoolean("overwrite_older", true)
        val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
        val shared = java.io.File(home, ".agents/skills")
        val agentDirs = mapOf(
            "claude" to java.io.File(System.getenv("CLAUDE_CONFIG_DIR")?.takeIf { it.isNotBlank() } ?: java.io.File(home, ".claude").path, "skills"),
            "codex" to java.io.File(System.getenv("CODEX_HOME")?.takeIf { it.isNotBlank() } ?: java.io.File(home, ".codex").path, "skills"),
            "agy" to java.io.File(home, ".gemini/antigravity/skills"),
            "opencode" to java.io.File(System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }?.let { "$it/opencode" } ?: java.io.File(home, ".config/opencode").path, "skills"),
            "dsh" to java.io.File(System.getenv("DSH_HOME")?.takeIf { it.isNotBlank() } ?: java.io.File(home, ".dsh").path, "skills")
        )
        val allRoots = listOf(shared) + agentDirs.values
        allRoots.forEach { it.mkdirs() }

        // Gather newest SKILL.md folder per skill id across all roots
        val newest = linkedMapOf<String, java.io.File>()
        allRoots.forEach { root ->
            root.listFiles()?.filter { it.isDirectory && java.io.File(it, "SKILL.md").isFile }?.forEach { dir ->
                val cur = newest[dir.name]
                val skillMtime = java.io.File(dir, "SKILL.md").lastModified()
                if (cur == null || skillMtime > java.io.File(cur, "SKILL.md").lastModified()) {
                    newest[dir.name] = dir
                }
            }
        }

        val syncedCounts = JSONObject()
        val copyDir: (java.io.File, java.io.File) -> Unit = { src, dst ->
            src.copyRecursively(dst, overwrite = true)
        }
        val targets = mapOf("shared" to shared) + agentDirs
        targets.forEach { (name, targetRoot) ->
            var copied = 0
            newest.forEach { (skillName, srcDir) ->
                if (srcDir.canonicalPath == java.io.File(targetRoot, skillName).canonicalPath) return@forEach
                val dstDir = java.io.File(targetRoot, skillName)
                val dstSkill = java.io.File(dstDir, "SKILL.md")
                val srcSkill = java.io.File(srcDir, "SKILL.md")
                if (!dstSkill.exists() || (overwriteOlder && srcSkill.lastModified() > dstSkill.lastModified())) {
                    runCatching { copyDir(srcDir, dstDir); copied++ }
                }
            }
            syncedCounts.put(name, copied)
        }
        json(JSONObject().apply {
            put("total_unique_skills", newest.size)
            put("skills", JSONArray(newest.keys.toList()))
            put("synced_per_target", syncedCounts)
            put("shared_dir", shared.absolutePath)
        })
    }

    /** Public UI wrapper to hand off a chat/task to another agent using the exact same MCP logic. */
    suspend fun handoffFromUi(sourceId: String, targetAgent: AgentKind, reason: String = "user_ui_switch"): Result<String> = runCatching {
        val args = JSONObject()
            .put("id", sourceId)
            .put("to_agent", targetAgent.name.lowercase())
            .put("reason", reason)
            .put("stop_source", true)
            .put("open", true)
        val res = handoffToAgent(args, JarvisManagers.VOICE)
        if (res.optBoolean("isError", false)) {
            error(res.optJSONArray("content")?.optJSONObject(0)?.optString("text") ?: "Handoff failed")
        }
        "Switched to ${targetAgent.name.lowercase()}"
    }

    /** Public UI wrapper to sync all installed skills across all 5 coding agents. */
    suspend fun syncSharedSkillsFromUi(context: Context): Result<String> = runCatching {
        val res = syncSharedSkills(context, JSONObject().put("overwrite_older", true))
        val text = res.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        val obj = runCatching { JSONObject(text) }.getOrNull()
        val total = obj?.optInt("total_unique_skills") ?: 0
        "Synced $total skill(s) across all 5 agents"
    }

    private fun listPermissions(caller: String): JSONObject {
        val list = JarvisController.pendingFor(caller)
        return json(JSONObject().apply {
            put("count", list.size)
            put("items", JSONArray().apply {
                list.forEach {
                    put(JSONObject().put("key", it.key).put("from", it.source).put("chat_id", it.chatId)
                        .put("tool", it.tool).put("wants_to", it.summary).put("risk", it.risk.name.lowercase()))
                }
            })
        })
    }

    // ---------------- GitHub

    /** Null when GitHub works here; otherwise why not, and what the user should do. */
    private suspend fun githubProblem(context: Context): String? {
        val gh = ai.antigem.data.github.GitHubManager
        val s = gh.statusNow(context)
        val where = when {
            gh.remote -> "on the server"
            gh.chroot -> "in Ubuntu"
            else -> "in the terminal"
        }
        return when {
            s.ghInstalled != true -> "The GitHub CLI (gh) isn't installed $where. Open Settings → GitHub (jarvis_open_settings section=github) to install it" +
                (if (gh.manualInstall) " (in Ubuntu chroot and server mode the user installs it themselves)." else ".")
            !s.signedIn -> "Not signed in to GitHub. Open Settings → GitHub (jarvis_open_settings section=github) so the user can sign in."
            s.authProblem != null -> "The GitHub login stopped working: ${s.authProblem} The user can sign in again in Settings → GitHub."
            else -> null
        }
    }

    private suspend fun githubStatus(context: Context): JSONObject {
        val gh = ai.antigem.data.github.GitHubManager
        val s = gh.statusNow(context)
        return json(JSONObject().apply {
            put("runs_on", when { gh.remote -> "server"; gh.chroot -> "ubuntu"; else -> "phone" })
            put("gh_installed", s.ghInstalled == true)
            s.ghVersion?.let { put("gh_version", it) }
            put("signed_in", s.signedIn)
            s.authProblem?.let { put("problem", it) }
            s.account?.let { a ->
                put("account", JSONObject().apply {
                    put("login", a.login); put("url", a.htmlUrl)
                    a.name?.let { put("name", it) }
                    put("email", a.email ?: "private")
                    put("public_repos", a.publicRepos)
                    a.privateRepos?.let { put("private_repos", it) }
                    put("followers", a.followers); put("following", a.following)
                    a.plan?.let { put("plan", it) }
                })
            }
            s.accountError?.let { put("account_error", it) }
            s.scopes?.let { put("token_scopes", it) }
            put("git_installed", s.gitInstalled)
            put("git_uses_github_login", s.gitCredentialHelper)
            put("git_identity", if (s.gitUserName != null && s.gitUserEmail != null) "${s.gitUserName} <${s.gitUserEmail}>" else "not set")
            githubProblem(context)?.let { put("next_step", it) }
        })
    }

    private fun repoJson(r: ai.antigem.data.github.GitHubManager.Repo) = JSONObject().apply {
        put("full_name", r.fullName)
        put("visibility", if (r.isPrivate) "private" else "public")
        if (r.isFork) put("fork", true)
        if (r.isArchived) put("archived", true)
        r.description?.let { put("description", it.take(160)) }
        r.language?.let { put("language", it) }
        r.pushedAt?.let { put("pushed", it.take(10)) }
        if (r.stars > 0) put("stars", r.stars)
        put("clone_url", r.cloneUrl)
    }

    private suspend fun githubListRepos(context: Context, args: JSONObject): JSONObject {
        githubProblem(context)?.let { return error(it) }
        val repos = ai.antigem.data.github.GitHubManager.reposNow(args.optBoolean("reload"))
            .getOrElse { return error(it.message ?: "Couldn't load repositories") }
        val q = args.optString("query").trim()
        val list = repos.filter {
            q.isEmpty() || it.fullName.contains(q, true) || it.description?.contains(q, true) == true || it.language?.contains(q, true) == true
        }
        return json(pagedJson("repositories", list.map(::repoJson), args) { put("all_repositories", repos.size) })
    }

    /** "notes", "me/notes", "https://github.com/me/notes(.git)" → the repository (or just the URL for one not in the list). */
    private fun findRepo(repos: List<ai.antigem.data.github.GitHubManager.Repo>, wanted: String): Pair<String, ai.antigem.data.github.GitHubManager.Repo?>? {
        val w = wanted.trim().removeSuffix("/").removeSuffix(".git")
        val name = w.removePrefix("https://").removePrefix("http://").removePrefix("github.com/")
        val hit = repos.firstOrNull { it.fullName.equals(name, true) }
            ?: repos.firstOrNull { it.name.equals(name, true) }
            ?: repos.filter { it.fullName.contains(name, true) }.singleOrNull()
        if (hit != null) return hit.cloneUrl to hit
        if (w.startsWith("https://")) return "$w.git" to null
        if (name.count { it == '/' } == 1) return "https://github.com/$name.git" to null
        return null
    }

    private suspend fun githubClone(context: Context, args: JSONObject): JSONObject {
        githubProblem(context)?.let { return error(it) }
        val wanted = args.optString("repo").trim()
        if (wanted.isEmpty()) return error("repo is required")
        val repos = ai.antigem.data.github.GitHubManager.reposNow().getOrDefault(emptyList())
        val (url, repo) = findRepo(repos, wanted) ?: run {
            val close = repos.filter { it.name.contains(wanted.take(4), true) }.take(5).joinToString { it.fullName }
            return error("No repository matches \"$wanted\"." + (if (close.isNotEmpty()) " Close ones: $close." else "") + " Use jarvis_github_list_repos.")
        }
        val folder = args.optString("folder").trim().takeIf { it.isNotEmpty() }
        if (folder != null && !folder.matches(Regex("[A-Za-z0-9._-]+"))) return error("folder may only use letters, numbers, '.', '_' and '-'")
        val path = ai.antigem.data.github.GitHubManager.cloneNow(context, url, folder)
            .getOrElse { return error("Clone failed: ${it.message}") }
        val name = java.io.File(path).name
        if (args.optBoolean("open", true)) {
            val p = ProjectItem(name, path)
            IdeDaemonManager.setActiveProject(p)
            vm.onProjectChanged(path)
            runCatching { IdeDaemonManager.loadProjects() }
            if (args.optBoolean("show_ide", false)) vm.requestViewMode("IDE")
        }
        return text("Cloned ${repo?.fullName ?: url} into $path" + (if (args.optBoolean("open", true)) " and made it the active project." else "."))
    }

    private suspend fun githubCreateRepo(context: Context, args: JSONObject): JSONObject {
        githubProblem(context)?.let { return error(it) }
        val name = args.optString("name").trim().removeSuffix(".git")
        if (!name.matches(Regex("([A-Za-z0-9_.-]+/)?[A-Za-z0-9_.-]+"))) return error("name may only use letters, numbers, '.', '_' and '-' (optionally owner/name)")
        if (!args.has("private")) return error("private is required: ask the user whether it should be private or public")
        val projectArg = args.optString("project").trim()
        val dir = when {
            projectArg.isEmpty() -> null
            projectArg.equals("active", true) -> IdeDaemonManager.activeProject.value?.path ?: return error("No project is active.")
            else -> (findProject(projectArg) ?: return error("No project matches \"$projectArg\". Use jarvis_ide_list_projects.")).path
        }
        val remote = args.optString("remote").trim().ifEmpty { "origin" }
        if (!remote.matches(Regex("[A-Za-z0-9_.-]+"))) return error("remote may only use letters, numbers, '.', '_' and '-'")
        val result = ai.antigem.data.github.GitHubManager.createRepoNow(
            name = name,
            private = args.optBoolean("private", true),
            description = args.optString("description").trim().takeIf { it.isNotEmpty() },
            sourceDir = dir,
            push = args.optBoolean("push", true),
            remoteName = remote
        )
        return result.fold({ text(it) }, { error("Couldn't create the repository: ${it.message}") })
    }

    // ---------------- GitLab

    /** Null when GitLab works here; otherwise why not, and what the user should do. */
    private suspend fun gitlabProblem(context: Context): String? {
        val gl = ai.antigem.data.gitlab.GitLabManager
        val s = gl.statusNow(context)
        val where = when {
            gl.remote -> "on the server"
            gl.chroot -> "in Ubuntu"
            else -> "in the terminal"
        }
        return when {
            s.glabInstalled != true -> "The GitLab CLI (glab) isn't installed $where. Open Settings → GitLab (jarvis_open_settings section=gitlab) to install it" +
                (if (gl.manualInstall) " (in Ubuntu chroot and server mode the user installs it themselves)." else ".")
            !s.signedIn -> "Not signed in to GitLab (${s.host}). Open Settings → GitLab (jarvis_open_settings section=gitlab) so the user can sign in."
            s.authProblem != null -> "The GitLab login stopped working: ${s.authProblem} The user can sign in again in Settings → GitLab."
            else -> null
        }
    }

    private suspend fun gitlabStatus(context: Context): JSONObject {
        val gl = ai.antigem.data.gitlab.GitLabManager
        val s = gl.statusNow(context)
        return json(JSONObject().apply {
            put("runs_on", when { gl.remote -> "server"; gl.chroot -> "ubuntu"; else -> "phone" })
            put("host", s.host)
            put("glab_installed", s.glabInstalled == true)
            s.glabVersion?.let { put("glab_version", it) }
            put("signed_in", s.signedIn)
            s.authProblem?.let { put("problem", it) }
            s.account?.let { a ->
                put("account", JSONObject().apply {
                    put("login", a.login); put("url", a.htmlUrl)
                    a.name?.let { put("name", it) }
                    put("email", a.email ?: "private")
                    a.organization?.let { put("organization", it) }
                    put("followers", a.followers); put("following", a.following)
                })
            }
            s.accountError?.let { put("account_error", it) }
            put("git_installed", s.gitInstalled)
            put("git_uses_gitlab_login", s.gitCredentialHelper)
            put("git_identity", if (s.gitUserName != null && s.gitUserEmail != null) "${s.gitUserName} <${s.gitUserEmail}>" else "not set")
            gitlabProblem(context)?.let { put("next_step", it) }
        })
    }

    private fun gitlabRepoJson(r: ai.antigem.data.gitlab.GitLabManager.Repo) = JSONObject().apply {
        put("full_name", r.fullName)
        put("visibility", when { r.isPrivate -> "private"; r.isInternal -> "internal"; else -> "public" })
        if (r.isFork) put("fork", true)
        if (r.isArchived) put("archived", true)
        r.description?.let { put("description", it.take(160)) }
        r.pushedAt?.let { put("last_activity", it.take(10)) }
        if (r.stars > 0) put("stars", r.stars)
        put("clone_url", r.cloneUrl)
    }

    private suspend fun gitlabListRepos(context: Context, args: JSONObject): JSONObject {
        gitlabProblem(context)?.let { return error(it) }
        val repos = ai.antigem.data.gitlab.GitLabManager.reposNow(args.optBoolean("reload"))
            .getOrElse { return error(it.message ?: "Couldn't load repositories") }
        val q = args.optString("query").trim()
        val list = repos.filter {
            q.isEmpty() || it.fullName.contains(q, true) || it.description?.contains(q, true) == true
        }
        return json(pagedJson("repositories", list.map(::gitlabRepoJson), args) { put("all_repositories", repos.size) })
    }

    /** "notes", "group/notes", "group/sub/notes", "https://<host>/group/notes(.git)" → clone URL and optional repo. */
    private fun findGitLabRepo(
        repos: List<ai.antigem.data.gitlab.GitLabManager.Repo>,
        wanted: String,
        host: String
    ): Pair<String, ai.antigem.data.gitlab.GitLabManager.Repo?>? {
        val w = wanted.trim().removeSuffix("/").removeSuffix(".git")
        val name = w.removePrefix("https://").removePrefix("http://").removePrefix("$host/")
        val hit = repos.firstOrNull { it.fullName.equals(name, true) }
            ?: repos.firstOrNull { it.name.equals(name, true) }
            ?: repos.filter { it.fullName.contains(name, true) }.singleOrNull()
        if (hit != null) return hit.cloneUrl to hit
        if (w.startsWith("https://")) return "$w.git" to null
        if (name.contains('/') && !name.startsWith('/') && !name.endsWith('/')) return "https://$host/$name.git" to null
        return null
    }

    private suspend fun gitlabClone(context: Context, args: JSONObject): JSONObject {
        gitlabProblem(context)?.let { return error(it) }
        val wanted = args.optString("repo").trim()
        if (wanted.isEmpty()) return error("repo is required")
        val gl = ai.antigem.data.gitlab.GitLabManager
        val repos = gl.reposNow().getOrDefault(emptyList())
        val (url, repo) = findGitLabRepo(repos, wanted, gl.state.value.host) ?: run {
            val close = repos.filter { it.name.contains(wanted.take(4), true) }.take(5).joinToString { it.fullName }
            return error("No GitLab project matches \"$wanted\"." + (if (close.isNotEmpty()) " Close ones: $close." else "") + " Use jarvis_gitlab_list_repos.")
        }
        val folder = args.optString("folder").trim().takeIf { it.isNotEmpty() }
        if (folder != null && !folder.matches(Regex("[A-Za-z0-9._-]+"))) return error("folder may only use letters, numbers, '.', '_' and '-'")
        val path = gl.cloneNow(context, url, folder)
            .getOrElse { return error("Clone failed: ${it.message}") }
        val name = java.io.File(path).name
        if (args.optBoolean("open", true)) {
            val p = ProjectItem(name, path)
            IdeDaemonManager.setActiveProject(p)
            vm.onProjectChanged(path)
            runCatching { IdeDaemonManager.loadProjects() }
            if (args.optBoolean("show_ide", false)) vm.requestViewMode("IDE")
        }
        return text("Cloned ${repo?.fullName ?: url} into $path" + (if (args.optBoolean("open", true)) " and made it the active project." else "."))
    }

    private suspend fun gitlabCreateRepo(context: Context, args: JSONObject): JSONObject {
        gitlabProblem(context)?.let { return error(it) }
        val name = args.optString("name").trim().removeSuffix(".git")
        if (!name.matches(Regex("([A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+"))) return error("name may only use letters, numbers, '.', '_' and '-' (optionally group/name)")
        if (!args.has("private")) return error("private is required: ask the user whether it should be private or public")
        val projectArg = args.optString("project").trim()
        val dir = when {
            projectArg.isEmpty() -> null
            projectArg.equals("active", true) -> IdeDaemonManager.activeProject.value?.path ?: return error("No project is active.")
            else -> (findProject(projectArg) ?: return error("No project matches \"$projectArg\". Use jarvis_ide_list_projects.")).path
        }
        val remote = args.optString("remote").trim().ifEmpty { "origin" }
        if (!remote.matches(Regex("[A-Za-z0-9_.-]+"))) return error("remote may only use letters, numbers, '.', '_' and '-'")
        val result = ai.antigem.data.gitlab.GitLabManager.createRepoNow(
            name = name,
            private = args.optBoolean("private", true),
            description = args.optString("description").trim().takeIf { it.isNotEmpty() },
            sourceDir = dir,
            push = args.optBoolean("push", true),
            remoteName = remote
        )
        return result.fold({ text(it) }, { error("Couldn't create the project: ${it.message}") })
    }

    // ---------------- IDE

    private suspend fun projects(): List<ProjectItem> {
        val cached = IdeDaemonManager.projects.value
        if (cached.isNotEmpty()) return cached
        return runCatching { IdeDaemonManager.loadProjects() }.getOrDefault(emptyList())
    }

    private suspend fun findProject(text: String): ProjectItem? {
        val t = text.trim().trimEnd('/').lowercase()
        val all = projects()
        return all.firstOrNull { it.path.equals(text.trim().trimEnd('/'), true) }
            ?: all.firstOrNull { it.name.equals(t, true) }
            ?: all.firstOrNull { it.name.lowercase().contains(t) }
            ?: all.firstOrNull { it.path.lowercase().contains(t) }
            ?: if (text.startsWith("/") && java.io.File(text).isDirectory) ProjectItem(java.io.File(text).name, text.trimEnd('/')) else null
    }

    private suspend fun ideListProjects(args: JSONObject): JSONObject {
        val q = args.optString("query").lowercase()
        val active = IdeDaemonManager.activeProject.value?.path
        val list = projects().filter { q.isEmpty() || it.name.lowercase().contains(q) || it.path.lowercase().contains(q) }
        return json(pagedJson("projects", list.map { JSONObject().put("name", it.name).put("path", it.path).put("active", it.path == active) }, args))
    }

    private suspend fun ideOpenProject(args: JSONObject): JSONObject {
        val wanted = args.optString("project").trim()
        if (wanted.isEmpty()) return error("project is required")
        val p = findProject(wanted) ?: return error("No project matches \"$wanted\". Use jarvis_ide_list_projects.")
        IdeDaemonManager.setActiveProject(p)
        vm.onProjectChanged(p.path)
        if (args.optBoolean("show_ide", true)) vm.requestViewMode("IDE")
        return text("Opened project ${p.name}.")
    }

    private suspend fun resolveFile(file: String): Pair<String, String>? {
        val project = IdeDaemonManager.activeProject.value
        val f = file.trim()
        if (f.startsWith("/") || f.startsWith("~")) return f to f.substringAfterLast('/')
        if (project != null && f.contains('/')) {
            val p = project.path.trimEnd('/') + "/" + f.removePrefix("./")
            if (ai.antigem.data.files.FileExplorerApi.stat(p).isSuccess) return p to f.substringAfterLast('/')
        }
        // just a name: search the project's files by name on the bridge (no full file tree download)
        val root = project?.path ?: return null
        val files = ai.antigem.data.files.FileExplorerApi.searchFileNames(root, f.substringAfterLast('/'), limit = 200)
        val lower = f.lowercase()
        val hit = files.firstOrNull { it.name.equals(f, true) }
            ?: files.firstOrNull { it.path.lowercase().endsWith("/$lower") }
            ?: files.firstOrNull { it.name.lowercase().startsWith(lower) }
            ?: files.firstOrNull { it.name.lowercase().contains(lower) }
        return hit?.let { it.path to it.name }
    }

    private suspend fun ideOpenFile(args: JSONObject): JSONObject {
        val file = args.optString("file").trim()
        if (file.isEmpty()) return error("file is required")
        args.optString("project").trim().takeIf { it.isNotEmpty() }?.let { pn ->
            val p = findProject(pn) ?: return error("No project matches \"$pn\".")
            if (IdeDaemonManager.activeProject.value?.path != p.path) { IdeDaemonManager.setActiveProject(p); vm.onProjectChanged(p.path) }
        }
        val (path, name) = resolveFile(file) ?: return error("Could not find \"$file\" in the active project. Open the right project first.")
        when (val r = ai.antigem.data.files.IdeFileLauncher.open(path, name, -1)) {
            is ai.antigem.data.files.IdeFileLauncher.Outcome.Opened -> Unit
            is ai.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> return error("$name is a binary file and cannot be opened in the editor.")
            is ai.antigem.data.files.IdeFileLauncher.Outcome.Failed -> return error(r.message)
        }
        if (args.optBoolean("show_ide", true)) vm.requestViewMode("IDE")
        return text("Opened $name.")
    }

    private fun ideCloseFile(args: JSONObject): JSONObject {
        val tabs = IdeDaemonManager.openTabs.value
        val want = args.optString("file").trim()
        val tab = if (want.isEmpty()) tabs.firstOrNull { it.path == IdeDaemonManager.activeTabPath.value }
        else tabs.firstOrNull { it.path == want || it.name.equals(want, true) || it.path.endsWith("/$want") }
        tab ?: return error("No such open file.")
        if (tab.isModified && !args.optBoolean("discard")) return error("${tab.name} has unsaved changes. Ask the user, then pass discard=true.")
        IdeDaemonManager.closeTab(tab.path)
        return text("Closed ${tab.name}.")
    }

    private fun openFilesJson() = JSONObject().apply {
        val tabs = IdeDaemonManager.openTabs.value
        put("active", IdeDaemonManager.activeTabPath.value ?: JSONObject.NULL)
        put("files", JSONArray().apply {
            tabs.forEach { put(JSONObject().put("name", it.name).put("path", it.path).put("unsaved", it.isModified)) }
        })
    }
}
