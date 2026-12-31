package ai.antigem.data.automation

import org.json.JSONArray

/**
 * Tiered risk classifier for autonomous Android device actions:
 * - TIER_0: Safe read-only, navigation, media, timers, and status queries.
 * - TIER_1: State-changing actions (sending messages, installing apps, modifying settings) — warn/confirm.
 * - TIER_2: High-risk or destructive patterns (wipes, banking/payment apps, root destructive shell) — block unless explicit override.
 */
object DeviceSafetyPolicy {
    enum class Tier { TIER_0, TIER_1, TIER_2 }

    data class Verdict(val tier: Tier, val reason: String) {
        val allowedWithoutPrompt: Boolean get() = tier == Tier.TIER_0
        val blocked: Boolean get() = tier == Tier.TIER_2
    }

    private val destructiveShellPatterns = listOf(
        Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*f?\s+(/|/system|/data|/sdcard|/storage)(?=\s|$|/)"""),
        Regex("""\bmkfs(\.[a-z0-9]+)?\b"""),
        Regex("""\bdd\s+.*\bof=/dev/"""),
        Regex("""\brecovery\b.*--wipe_data"""),
        Regex("""\bpm\s+clear\s+ai\.(antigem|antipro)\b"""),
        Regex("""\bpm\s+uninstall\b.*\bai\.(antigem|antipro)\b"""),
        Regex("""\bsettings\s+delete\s+secure\b""")
    )

    private val sensitivePackageHints = listOf(
        "bank", "pay", "wallet", "upi", "phonepe", "gpay", "paytm", "authenticator", "bitwarden", "keepass", "1password"
    )

    fun classifyShellCommand(command: String): Verdict {
        val cmd = command.trim()
        if (cmd.isEmpty()) return Verdict(Tier.TIER_0, "Empty command")
        destructiveShellPatterns.firstOrNull { it.containsMatchIn(cmd) }?.let {
            return Verdict(Tier.TIER_2, "Blocked destructive shell command matching safety rule.")
        }
        val lower = cmd.lowercase()
        if (lower.startsWith("pm install") || lower.startsWith("pm uninstall") ||
            lower.startsWith("am force-stop") || lower.startsWith("settings put") ||
            lower.startsWith("svc ") || lower.startsWith("reboot")
        ) {
            return Verdict(Tier.TIER_1, "System-modifying shell command.")
        }
        return Verdict(Tier.TIER_0, "Standard shell command.")
    }

    fun classifyStep(tool: String, packageName: String = "", command: String = "", textLength: Int = 0): Verdict {
        val clean = tool.trim().lowercase().removePrefix("android_")
        return when (clean) {
            "launch_app" -> {
                val pkg = packageName.lowercase()
                if (sensitivePackageHints.any { pkg.contains(it) }) {
                    Verdict(Tier.TIER_2, "Sensitive/financial/auth app launch requires explicit user action ($pkg).")
                } else Verdict(Tier.TIER_0, "Launch app")
            }
            "install_apk", "uninstall_app", "force_stop_app" ->
                Verdict(Tier.TIER_1, "App lifecycle action ($clean).")
            "adb_shell" -> classifyShellCommand(command)
            "type_text" ->
                if (textLength > 500) Verdict(Tier.TIER_1, "Large text input.") else Verdict(Tier.TIER_0, "Type text")
            else -> Verdict(Tier.TIER_0, "UI navigation/input")
        }
    }

    fun classifyBatch(actions: JSONArray): Verdict {
        var highest = Tier.TIER_0
        var reason = "Safe UI batch."
        for (i in 0 until actions.length()) {
            val step = actions.optJSONObject(i) ?: continue
            val args = step.optJSONObject("args") ?: continue
            val stepVerdict = classifyStep(
                tool = step.optString("tool"),
                packageName = args.optString("package"),
                command = args.optString("command"),
                textLength = args.optString("text").length
            )
            if (stepVerdict.tier.ordinal > highest.ordinal) {
                highest = stepVerdict.tier
                reason = stepVerdict.reason
            }
            if (highest == Tier.TIER_2) break
        }
        return Verdict(highest, reason)
    }
}
