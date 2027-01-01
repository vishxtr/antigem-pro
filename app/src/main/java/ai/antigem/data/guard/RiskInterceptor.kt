package ai.antigem.data.guard

import java.io.File
import java.util.Locale

/**
 * Module 2: Destructive command interceptor (`RiskInterceptor`).
 *
 * Parses chained shell segments (`&&`, `||`, `;`, `|`), fails closed on dynamic indirection
 * (`eval`, `sh -c`, `$(...)`, piped interpreters), classifies into 4 risk tiers, and computes
 * bounded dry-run impact previews strictly capped at **50 ms** and **1,000 entries**.
 */
object RiskInterceptor {

    const val PREVIEW_MAX_MS = 50L
    const val PREVIEW_MAX_ENTRIES = 1_000

    private val CHAIN_SPLIT_REGEX = Regex("""(?:\s*(?:&&|\|\||[;|])\s*)""")
    private val CRITICAL_PATTERNS = listOf(
        Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*f?\s+/(?:\s|$)"""),
        Regex("""\brm\s+-[a-zA-Z]*f[a-zA-Z]*r?\s+/(?:\s|$)"""),
        Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*f?\s+~(?:\s|$|/)"""),
        Regex("""\bdd\s+if=.*\bof=/dev/"""),
        Regex("""\bmkfs\."""),
        Regex(""":\(\)\s*\{\s*:\|\s*:&\s*\}\s*;\s*:"""),
        Regex(""">\s*/(?:system|vendor)/""")
    )

    private val INDIRECTION_PATTERNS = listOf(
        Regex("""\beval\s+"""),
        Regex("""\b(?:sh|bash|zsh)\s+-c\s+"""),
        Regex("""\bpython3?\s+-c\s+"""),
        Regex("""\bnode\s+-e\s+"""),
        Regex("""\$\("""),
        Regex("""`[^`]+`"""),
        Regex("""\b(?:curl|wget)\b.*\|\s*(?:sh|bash)"""),
        Regex("""\bbase64\s+-d\b.*\|\s*(?:sh|bash)""")
    )

    private val HIGH_PATTERNS = listOf(
        Regex("""\bgit\s+push\s+(?:--force|-f\b|--force-with-lease)"""),
        Regex("""\bgit\s+reset\s+--hard\b"""),
        Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*f?\s+"""),
        Regex("""\badb\s+uninstall\b"""),
        Regex("""\bdrop\s+table\b""", RegexOption.IGNORE_CASE)
    )

    private val MEDIUM_PATTERNS = listOf(
        Regex("""\bgit\s+push\b"""),
        Regex("""\b(?:pkg|apt|apt-get)\s+install\b"""),
        Regex("""\bpip3?\s+install\b"""),
        Regex("""\bcurl\b.*(?:-X\s*POST|-d\s|--data)""", RegexOption.IGNORE_CASE),
        Regex("""\bwget\b.*--post-""", RegexOption.IGNORE_CASE)
    )

    private val LOW_ALLOW_BINS = setOf(
        "ls", "rg", "grep", "cat", "head", "tail", "echo", "pwd", "find", "which", "wc"
    )

    fun evaluate(inv: ToolInvocation): Verdict {
        return when (val tool = inv.tool) {
            is ToolKind.DirectExec -> {
                val joined = (listOf(tool.bin) + tool.args).joinToString(" ")
                val binName = tool.bin.trim().substringAfterLast('/').lowercase(Locale.US)
                if (binName in LOW_ALLOW_BINS && !joined.contains("..")) {
                    Verdict.Allow
                } else {
                    inspectCommandString(joined, tool.cwd)
                }
            }
            is ToolKind.ShellExec -> inspectCommandString(tool.command, tool.cwd)
            is ToolKind.FileWrite -> {
                val lower = tool.path.lowercase(Locale.US)
                if (lower.endsWith("build.gradle.kts") || lower.endsWith("cargo.toml")) {
                    Verdict.RequireApproval(
                        riskLevel = RiskLevel.MEDIUM,
                        summary = "Editing build manifest: ${tool.path}",
                        impactPreview = listOf("bytes=${tool.bytesLen}", "hash=${tool.contentHash.take(12)}"),
                        requireBiometric = false
                    )
                } else Verdict.Allow
            }
            is ToolKind.GitOp -> {
                val joined = "git ${tool.subcommand} ${tool.args.joinToString(" ")}".trim()
                inspectCommandString(joined, inv.workspaceRoot)
            }
            else -> Verdict.Allow
        }
    }

    fun inspectCommandString(command: String, cwd: String = ""): Verdict {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return Verdict.Allow

        // 0. Native Rust fast path (arm64-v8a libantipro_core.so); falls through to Kotlin on JVM tests
        ai.antigem.data.pro.AntiproRustCore.guardEvalCommandOrNull(trimmed)?.let { code ->
            when {
                code == "allow" -> return Verdict.Allow
                code == "deny:risk_critical_block" -> return Verdict.Deny("risk_critical_block", "Blocked critical destructive command.")
                code.startsWith("approval:high:biometric:") -> {
                    val reason = code.removePrefix("approval:high:biometric:")
                    return Verdict.RequireApproval(
                        riskLevel = RiskLevel.HIGH,
                        summary = "High-risk command ($reason)",
                        impactPreview = boundedPreview(trimmed, cwd),
                        requireBiometric = true
                    )
                }
                code.startsWith("approval:medium:tap:") -> {
                    val reason = code.removePrefix("approval:medium:tap:")
                    return Verdict.RequireApproval(
                        riskLevel = RiskLevel.MEDIUM,
                        summary = "Medium-risk command ($reason)",
                        impactPreview = listOf("cmd=${trimmed.take(140)}"),
                        requireBiometric = false
                    )
                }
            }
        }

        // 1. Critical hard block across full string first
        if (CRITICAL_PATTERNS.any { it.containsMatchIn(trimmed) }) {
            return Verdict.Deny("risk_critical_block", "Blocked critical destructive command.")
        }

        // 2. Fail-closed on dynamic indirection / piped interpreters
        if (INDIRECTION_PATTERNS.any { it.containsMatchIn(trimmed) }) {
            return Verdict.RequireApproval(
                riskLevel = RiskLevel.HIGH,
                summary = "Dynamic indirection / piped interpreter detected",
                impactPreview = listOf("cmd=${trimmed.take(140)}"),
                requireBiometric = true
            )
        }

        // 3. Inspect every chained segment independently
        val segments = trimmed.split(CHAIN_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
        var highestMedium: String? = null
        for (seg in segments) {
            if (CRITICAL_PATTERNS.any { it.containsMatchIn(seg) }) {
                return Verdict.Deny("risk_critical_block", "Blocked critical command segment: ${seg.take(80)}")
            }
            if (HIGH_PATTERNS.any { it.containsMatchIn(seg) }) {
                val preview = boundedPreview(seg, cwd)
                return Verdict.RequireApproval(
                    riskLevel = RiskLevel.HIGH,
                    summary = "High-risk command: ${seg.take(100)}",
                    impactPreview = preview,
                    requireBiometric = true
                )
            }
            if (MEDIUM_PATTERNS.any { it.containsMatchIn(seg) }) {
                highestMedium = seg
            }
        }
        if (highestMedium != null) {
            return Verdict.RequireApproval(
                riskLevel = RiskLevel.MEDIUM,
                summary = "Medium-risk command: ${highestMedium.take(100)}",
                impactPreview = listOf("cmd=${highestMedium.take(140)}"),
                requireBiometric = false
            )
        }
        return Verdict.Allow
    }

    /** Bounded non-destructive dry-run preview (strictly capped at 50 ms & 1,000 entries). */
    fun boundedPreview(segment: String, cwd: String): List<String> {
        val rmMatch = Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*f?\s+([^\s;|&]+)""").find(segment)
        if (rmMatch != null) {
            val rawTarget = rmMatch.groupValues[1].trim('"', '\'')
            val target = if (rawTarget.startsWith("/")) File(rawTarget) else if (cwd.isNotBlank()) File(cwd, rawTarget) else File(rawTarget)
            return countFilesBounded(target)
        }
        if (segment.contains("git reset --hard")) {
            return listOf("Discards all uncommitted working-tree changes in ${cwd.ifBlank { "repo" }}.")
        }
        if (segment.contains("git push")) {
            return listOf("Force-updates remote branch (cannot be undone easily without reflog).")
        }
        return listOf("segment=${segment.take(140)}")
    }

    private fun countFilesBounded(target: File): List<String> {
        if (!target.exists()) return listOf("Target does not exist: ${target.path}")
        val deadlineNs = System.nanoTime() + PREVIEW_MAX_MS * 1_000_000L
        var files = 0
        var bytes = 0L
        var capped = false
        val stack = ArrayDeque<File>()
        stack.addLast(target)
        while (stack.isNotEmpty()) {
            if (files >= PREVIEW_MAX_ENTRIES || System.nanoTime() >= deadlineNs) {
                capped = true
                break
            }
            val cur = stack.removeLast()
            if (cur.isFile) {
                files++
                bytes += cur.length()
            } else if (cur.isDirectory) {
                cur.listFiles()?.forEach { child -> stack.addLast(child) }
            }
        }
        val kb = bytes / 1024L
        return if (capped) {
            listOf("Deletes >$PREVIEW_MAX_ENTRIES files (scan capped) under ${target.name} (~$kb KB+)")
        } else {
            listOf("Deletes $files file(s) (~$kb KB) under ${target.name}")
        }
    }
}
