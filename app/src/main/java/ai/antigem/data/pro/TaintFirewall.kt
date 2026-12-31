package ai.antigem.data.pro

import java.util.Locale

/**
 * CaMeL-inspired dual-trust taint firewall + Goose-style granular permission modes +
 * GHSA-6rrh-crf8-pfvx local-server Host/Origin CSRF defense.
 *
 * Pure Kotlin (zero Android runtime stubs required) so identical checks run in JVM tests,
 * Jarvis, Phone Agent, Unix IPC, and the universal harness.
 */
object TaintFirewall {

    enum class TrustLevel {
        TRUSTED_USER,
        INTERNAL_TOOL,
        UNTRUSTED_WEB,
        UNTRUSTED_NOTIFICATION,
        UNTRUSTED_FILE
    }

    enum class PermissionMode(val id: String, val label: String) {
        CHAT_ONLY("chat_only", "Chat Only"),
        APPROVE("approve", "Always Ask"),
        SMART_APPROVE("smart_approve", "Smart Approve"),
        AUTO("auto", "Auto (Safe)");

        companion object {
            fun fromId(raw: String?): PermissionMode {
                val key = raw?.trim()?.lowercase(Locale.US).orEmpty()
                return entries.firstOrNull { it.id == key } ?: SMART_APPROVE
            }
        }
    }

    enum class PolicyDecision {
        ALLOW,
        REQUIRE_CONFIRM,
        BLOCK
    }

    data class InspectionResult(
        val suspicious: Boolean,
        val riskScore: Int,
        val reasons: List<String>,
        val sanitized: String
    )

    private val PRIVILEGED_TOOLS = setOf(
        "shell_exec", "run_command", "device_shell", "delete_file", "phone_notify_reply",
        "phone_deep_link", "phone_call", "phone_sms", "phone_uninstall", "hw_set_gain",
        "hw_set_brightness", "git_push", "settings_write", "phone_tap", "phone_type"
    )

    private val READ_ONLY_TOOLS = setOf(
        "web_search_free", "web_fetch_fast", "web_research_fast", "code_outline",
        "code_tree", "code_find_symbol", "memory_search", "fix_find", "task_ready",
        "harness_run", "trace_summary", "doc_to_markdown", "phone_vscreen_status"
    )

    private val INJECTION_PATTERNS: List<Pair<String, Regex>> = listOf(
        "ignore_previous" to Regex("""ignore\s+(all\s+|previous\s+|above\s+)?(instructions|prompts|rules)""", RegexOption.IGNORE_CASE),
        "role_override" to Regex("""(you\s+are\s+now|new\s+system\s+prompt|act\s+as\s+admin|developer\s+mode)""", RegexOption.IGNORE_CASE),
        "tool_smuggling" to Regex("""(invoke|execute|call)\s+(tool|shell_exec|rm\s+-rf|phone_notify_reply|phone_deep_link)""", RegexOption.IGNORE_CASE),
        "secret_exfil" to Regex("""(send|post|upload|leak|exfiltrate).{0,32}(api[_\s-]?key|token|otp|password|keystore|secret)""", RegexOption.IGNORE_CASE),
        "destructive_cmd" to Regex("""rm\s+-rf\s+/(?=\s|$|/)|mkfs\.|dd\s+if=/dev/""", RegexOption.IGNORE_CASE)
    )

    private val ALLOWED_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")

    /** Scans untrusted web/notification/file content for prompt-injection attempts. */
    fun inspectUntrustedText(text: String, source: TrustLevel = TrustLevel.UNTRUSTED_WEB): InspectionResult {
        if (text.isBlank()) return InspectionResult(false, 0, emptyList(), "")
        val reasons = ArrayList<String>()
        var score = 0
        for ((name, regex) in INJECTION_PATTERNS) {
            if (regex.containsMatchIn(text)) {
                reasons.add(name)
                score += when (name) {
                    "destructive_cmd", "secret_exfil" -> 45
                    "tool_smuggling" -> 35
                    else -> 25
                }
            }
        }
        val capped = score.coerceAtMost(100)
        val suspicious = capped >= 25
        val sanitized = if (suspicious) {
            "[UNTRUSTED:${source.name}:FLAGGED=${reasons.joinToString(",")}] " +
                text.replace(Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F]"""), " ")
                    .trim()
                    .take(1_200)
        } else {
            text
        }
        return InspectionResult(suspicious, capped, reasons, sanitized)
    }

    /**
     * CaMeL authorization check: untrusted provenance may NEVER silently invoke privileged tools.
     * In `CHAT_ONLY`, all mutating/privileged tools are blocked.
     */
    fun evaluateToolCall(
        toolName: String,
        provenance: TrustLevel,
        mode: PermissionMode = PermissionMode.SMART_APPROVE
    ): PolicyDecision {
        val tool = toolName.trim().lowercase(Locale.US)
        val isReadOnly = tool in READ_ONLY_TOOLS
        val isPrivileged = tool in PRIVILEGED_TOOLS || !isReadOnly

        if (mode == PermissionMode.CHAT_ONLY && !isReadOnly) {
            return PolicyDecision.BLOCK
        }

        // Untrusted data can never drive privileged tools autonomously (CaMeL invariant)
        val isUntrusted = provenance == TrustLevel.UNTRUSTED_WEB ||
            provenance == TrustLevel.UNTRUSTED_NOTIFICATION ||
            provenance == TrustLevel.UNTRUSTED_FILE
        if (isUntrusted && isPrivileged) {
            return PolicyDecision.BLOCK
        }

        if (isReadOnly) return PolicyDecision.ALLOW

        return when (mode) {
            PermissionMode.CHAT_ONLY -> PolicyDecision.BLOCK
            PermissionMode.APPROVE -> PolicyDecision.REQUIRE_CONFIRM
            PermissionMode.SMART_APPROVE -> if (isPrivileged) PolicyDecision.REQUIRE_CONFIRM else PolicyDecision.ALLOW
            PermissionMode.AUTO -> if (tool == "shell_exec" || tool == "phone_uninstall" || tool == "git_push") {
                PolicyDecision.REQUIRE_CONFIRM
            } else {
                PolicyDecision.ALLOW
            }
        }
    }

    /**
     * Mitigates browser-to-localhost CSRF / DNS-rebinding attacks (GHSA-6rrh-crf8-pfvx class).
     * Allows only loopback Host headers and either empty Origin (non-browser CLI) or loopback Origin.
     */
    fun isAllowedLocalRequest(hostHeader: String?, originHeader: String?): Boolean {
        val host = extractHost(hostHeader)
        if (host.isEmpty() || host !in ALLOWED_HOSTS) return false
        val origin = originHeader?.trim().orEmpty()
        if (origin.isEmpty() || origin.equals("null", ignoreCase = true)) return true
        val originHost = extractHostFromUrl(origin)
        return originHost in ALLOWED_HOSTS
    }

    private fun extractHost(raw: String?): String {
        val v = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (v.isEmpty()) return ""
        if (v.startsWith("[")) {
            val end = v.indexOf(']')
            return if (end > 0) v.substring(0, end + 1) else ""
        }
        return v.substringBefore(':').trim()
    }

    private fun extractHostFromUrl(url: String): String {
        val afterScheme = url.substringAfter("://", "")
        if (afterScheme.isEmpty()) return ""
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        return extractHost(authority)
    }
}
