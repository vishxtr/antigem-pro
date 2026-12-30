package ai.antigem.data.pro

/**
 * Freehand-inspired single compact meta-tool dispatcher.
 * Collapses multiple verbose tool schemas into ONE concise descriptor (`antipro_exec`)
 * to reduce prompt schema tokens on every agent turn while routing safely to internal actions.
 */
object CompactToolDispatcher {

    val ALLOWED_ACTIONS = setOf(
        "rtk_stats",
        "video_verify",
        "models_status",
        "blood_check",
        "bloodshot_template",
        "crm_summary",
        "briefing",
        "uv_rewrite",
        "thermal_status",
        "mcp_catalog"
    )

    /** Single compact schema replacing 10 separate tool definitions. */
    const val COMPACT_SCHEMA =
        "antipro_exec(action:rtk_stats|video_verify|models_status|blood_check|bloodshot_template|crm_summary|briefing|uv_rewrite|thermal_status|mcp_catalog,arg?:str)"

    fun isValidAction(action: String): Boolean = action.trim().lowercase() in ALLOWED_ACTIONS

    fun dispatchLocal(action: String, arg: String = ""): Pair<Boolean, String> {
        return when (action.trim().lowercase()) {
            "rtk_stats" -> true to "saved_bytes=${ToolOutputTrimmer.totalSavedBytes()} cmds=${ToolOutputTrimmer.commandsCompressed()} est_tok=${ToolOutputTrimmer.estimatedTokensSaved()}"
            "crm_summary" -> true to PropertyCrmStore.summaryLine()
            "briefing" -> true to DailyBriefingManager.generateText()
            "uv_rewrite" -> true to UvEnvHelper.rewritePipCommand(arg, uvAvailable = true)
            "thermal_status" -> true to ThermalGovernor.compactLabel()
            "mcp_catalog" -> true to DeferredMcpCatalog.compactIndex()
            "blood_check" -> {
                val safe = BloodBrowserMcpHelper.isSafePublicUrl(arg)
                true to if (safe) "SAFE_PUBLIC_URL" else "BLOCKED_UNSAFE_URL"
            }
            "bloodshot_template" -> true to BloodshotHelper.starterBeatTitleTemplate(arg.ifBlank { "AntiGem Pro" })
            "video_verify" -> {
                val sep = arg.indexOf('|')
                val parsedDur = if (sep > 0) arg.substring(0, sep).trim().toDoubleOrNull()?.takeIf { it.isFinite() } else null
                val dur = (parsedDur ?: 10.0).coerceAtLeast(0.1)
                val text = if (parsedDur != null && sep > 0) arg.substring(sep + 1) else arg
                val res = VideoVerifyGate.verify(text, durationSeconds = dur)
                true to res.formatReport()
            }
            "models_status" -> true to "specs=${LocalModelRegistry.SPECS.size} mobile_thr=${ThermalGovernor.recommendedThreads(Runtime.getRuntime().availableProcessors())}"
            else -> false to "Unknown action: $action"
        }
    }
}
