package ai.antigem.data.pro

/**
 * Deferred MCP tool discovery registry.
 *
 * Instead of injecting every tool's full JSON schema into every agent prompt (burning thousands
 * of input tokens per turn), agents see only a compact 1-line-per-tool catalog index and load
 * the full schema on demand via [describeTool].
 */
object DeferredMcpCatalog {

    data class ToolEntry(
        val name: String,
        val server: String,
        val oneLiner: String,
        val schemaJson: String
    )

    private val lock = Any()
    private val tools = LinkedHashMap<String, ToolEntry>()

    init {
        // Seed built-in AntiGem Pro tools so deferred discovery works out of the box.
        register(
            ToolEntry(
                name = "web_search",
                server = "antipro-web-search",
                oneLiner = "Zero-key DuckDuckGo web search (HTML + Lite fallback)",
                schemaJson = """{"name":"web_search","params":{"query":"string","limit":"int=5"}}"""
            )
        )
        register(
            ToolEntry(
                name = "blood_fetch",
                server = "blood-browser",
                oneLiner = "Fetch public HTTPS docs/pages as compact Markdown (no logins/private IPs)",
                schemaJson = """{"name":"blood_fetch","params":{"url":"https://...","max_chars":"int=12000"}}"""
            )
        )
        register(
            ToolEntry(
                name = "tinyasr_status",
                server = "antipro-voice",
                oneLiner = "Check offline TinyASR EN/HI/TinyLID readiness & thread cap",
                schemaJson = """{"name":"tinyasr_status","params":{}}"""
            )
        )
        register(
            ToolEntry(
                name = "repo_outline",
                server = "antipro-core",
                oneLiner = "Compact AST/symbol outline of a source file without full read",
                schemaJson = """{"name":"repo_outline","params":{"path":"string"}}"""
            )
        )
        register(
            ToolEntry(
                name = "antipro_exec",
                server = "antipro-ipc",
                oneLiner = "Compact multiplexed dispatcher for AntiGem Pro IPC commands",
                schemaJson = """{"name":"antipro_exec","params":{"cmd":"string","args":"object"}}"""
            )
        )
        register(
            ToolEntry(
                name = "code_graph_query",
                server = "antipro-core",
                oneLiner = "Query local Graphicle-style code symbol index (exact file:line)",
                schemaJson = """{"name":"code_graph_query","params":{"symbol":"string","limit":"int=12"}}"""
            )
        )
        register(
            ToolEntry(
                name = "uv_status",
                server = "antipro-core",
                oneLiner = "Check fast Rust uv Python manager status & rewrite pip commands",
                schemaJson = """{"name":"uv_status","params":{"cmd":"string?"}}"""
            )
        )
        register(
            ToolEntry(
                name = "memory_recovery",
                server = "antipro-memory",
                oneLiner = "Return compact compaction-recovery packet preserving pinned decisions",
                schemaJson = """{"name":"memory_recovery","params":{"max_chars":"int=2400"}}"""
            )
        )
        register(
            ToolEntry(
                name = "guard_eval",
                server = "antipro-guard",
                oneLiner = "Dry-run antipro-guard safety evaluation for a tool/command",
                schemaJson = """{"name":"guard_eval","params":{"tool":"string","command":"string?"}}"""
            )
        )
        register(
            ToolEntry(
                name = "guard_audit",
                server = "antipro-guard",
                oneLiner = "Fetch recent antipro-guard deny/approval/stall audit records",
                schemaJson = """{"name":"guard_audit","params":{"limit":"int=20"}}"""
            )
        )
        register(
            ToolEntry(
                name = "guard_profile",
                server = "antipro-guard",
                oneLiner = "Read the active antipro-guard capability profile",
                schemaJson = """{"name":"guard_profile","params":{}}"""
            )
        )
        register(
            ToolEntry(
                name = "desktop_preview_state",
                server = "antipro-desktop",
                oneLiner = "Read live X11 Mini Preview state (active, fps, audio, display)",
                schemaJson = """{"name":"desktop_preview_state","params":{}}"""
            )
        )
        register(
            ToolEntry(
                name = "bloodmotion_status",
                server = "antipro-bloodmotion",
                oneLiner = "Check BloodMotion v0.6.0 install & Ubuntu/glibc readiness",
                schemaJson = """{"name":"bloodmotion_status","params":{}}"""
            )
        )
        register(
            ToolEntry(
                name = "bloodmotion_install",
                server = "antipro-bloodmotion",
                oneLiner = "On-demand download & SHA-256 verify BloodMotion v0.6.0 linux-arm64 (46 MB)",
                schemaJson = """{"name":"bloodmotion_install","params":{}}"""
            )
        )
        register(
            ToolEntry(
                name = "bloodmotion_check",
                server = "antipro-bloodmotion",
                oneLiner = "Validate an HTML/video composition with BloodMotion",
                schemaJson = """{"name":"bloodmotion_check","params":{"target":"string"}}"""
            )
        )
        register(
            ToolEntry(
                name = "bloodmotion_render",
                server = "antipro-bloodmotion",
                oneLiner = "Headless HTML/CSS/SVG/JS -> MP4 render via BloodMotion (Ubuntu/glibc)",
                schemaJson = """{"name":"bloodmotion_render","params":{"input_path":"string","output_path":"string","extra_args":"string?"}}"""
            )
        )
    }

    fun register(entry: ToolEntry) {
        val cleanName = entry.name.trim()
        if (cleanName.isEmpty()) return
        synchronized(lock) {
            tools[cleanName.lowercase()] = entry.copy(name = cleanName)
        }
    }

    /** Ultra-compact catalog index (1 line per tool) for system prompts, optionally filtered by [query]. */
    fun compactIndex(query: String = ""): String = synchronized(lock) {
        val q = query.trim().lowercase()
        val matched = if (q.isEmpty()) tools.values.toList() else tools.values.filter {
            it.name.lowercase().contains(q) ||
                it.server.lowercase().contains(q) ||
                it.oneLiner.lowercase().contains(q)
        }
        if (matched.isEmpty()) return "No matching tools for '$q'."
        buildString {
            appendLine("Tools (${matched.size}; call describe(name) for schema):")
            for (t in matched) {
                append("- ").append(t.name).append(" [").append(t.server).append("]: ")
                    .appendLine(t.oneLiner)
            }
        }.trimEnd()
    }

    /** Loads the full schema JSON ONLY when requested by the agent. */
    fun describeTool(name: String): String? = synchronized(lock) {
        tools[name.trim().lowercase()]?.schemaJson
    }

    fun count(): Int = synchronized(lock) { tools.size }

    /** Estimates tokens saved per turn vs injecting all full schemas unconditionally. */
    fun estimatedTokensSavedPerTurn(): Int = synchronized(lock) {
        val fullChars = tools.values.sumOf { it.schemaJson.length + it.oneLiner.length + it.name.length + 12 }
        val indexChars = compactIndex().length
        ((fullChars - indexChars).coerceAtLeast(0)) / 4
    }
}
