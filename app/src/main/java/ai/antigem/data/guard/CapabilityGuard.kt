package ai.antigem.data.guard

import java.io.File
import java.util.Locale

/**
 * Module 1: Per-agent capability sandbox (`CapabilityGuard`).
 *
 * Enforces least-privilege filesystem, shell, Git, MCP, and Android Auto boundaries per
 * [CapabilityProfile], blocks traversal/sensitive paths, and scrubs sensitive secrets from
 * subprocess environments unless explicitly allowlisted.
 */
object CapabilityGuard {

    private val SENSITIVE_PATH_MARKERS = listOf(
        "/.ssh", "/data/data/com.termux", "/.android/debug.keystore", "release.jks", ".env"
    )

    private val SENSITIVE_ENV_KEYS = setOf(
        "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GITHUB_TOKEN", "GH_TOKEN",
        "GEMINI_API_KEY", "HF_TOKEN", "GOOGLE_API_KEY"
    )

    private val BUILD_TEST_BINS = setOf(
        "gradle", "./gradlew", "cargo", "npm", "npx", "pnpm", "yarn", "pytest",
        "python", "python3", "go", "rustc", "ls", "rg", "grep", "cat", "head", "tail", "find", "git"
    )

    private val REVIEWER_GIT_ALLOWED = setOf("status", "diff", "log", "show", "branch")
    private val BUILDER_GIT_ALLOWED = setOf("status", "diff", "log", "show", "branch", "add", "commit", "checkout", "switch", "stash")
    private val READ_ONLY_MCP_PREFIXES = listOf("list_", "get_", "read_", "search_", "find_", "trace_", "code_", "task_ready", "macro_list", "fix_find", "web_search", "web_fetch")

    fun evaluate(inv: ToolInvocation): Verdict? {
        val profile = inv.profileId
        return when (val tool = inv.tool) {
            is ToolKind.FileRead -> checkPath(tool.path, inv.workspaceRoot, write = false, profile)
            is ToolKind.FileWrite -> checkPath(tool.path, inv.workspaceRoot, write = true, profile)
            is ToolKind.ShellExec -> {
                if (profile == CapabilityProfile.REVIEWER) {
                    Verdict.Deny("cap_reviewer_no_shell", "Reviewer profile forbids ShellExec; use read-only tools.")
                } else null
            }
            is ToolKind.DirectExec -> {
                val binName = tool.bin.trim().substringAfterLast('/').lowercase(Locale.US)
                if (profile == CapabilityProfile.REVIEWER && binName !in setOf("ls", "rg", "grep", "cat", "head", "tail", "git", "find")) {
                    Verdict.Deny("cap_reviewer_exec_denied", "Reviewer profile forbids executing '$binName'.")
                } else if (profile == CapabilityProfile.BUILDER && binName !in BUILD_TEST_BINS && tool.bin.trim() != "./gradlew") {
                    Verdict.RequireApproval(
                        riskLevel = RiskLevel.MEDIUM,
                        summary = "Builder profile requesting unlisted binary: $binName",
                        impactPreview = listOf("bin=${tool.bin}", "args=${tool.args.joinToString(" ").take(120)}"),
                        requireBiometric = false
                    )
                } else null
            }
            is ToolKind.GitOp -> checkGit(tool.subcommand, tool.args, profile)
            is ToolKind.McpCall -> checkMcp(tool.server, tool.method, profile)
            is ToolKind.AndroidAuto -> {
                if (profile == CapabilityProfile.REVIEWER) {
                    Verdict.Deny("cap_reviewer_no_android_auto", "Reviewer profile forbids Android automation (${tool.action}).")
                } else null
            }
        }
    }

    private fun checkPath(rawPath: String, workspaceRoot: String, write: Boolean, profile: CapabilityProfile): Verdict? {
        val norm = rawPath.trim().replace('\\', '/')
        val normLower = norm.lowercase(Locale.US)
        if (normLower.contains("/../") || normLower.endsWith("/..") || normLower == "..") {
            return Verdict.Deny("cap_path_traversal", "Path traversal ('..') is blocked: $rawPath")
        }
        val fileName = normLower.substringAfterLast('/')
        if (SENSITIVE_PATH_MARKERS.any { normLower.contains(it) } || fileName == ".env" || fileName.startsWith(".env.")) {
            return Verdict.Deny("cap_sensitive_path", "Access to sensitive path is blocked: $rawPath")
        }
        if (workspaceRoot.isNotBlank()) {
            val rootNorm = runCatching { File(workspaceRoot).canonicalPath }.getOrDefault(workspaceRoot).replace('\\', '/').trimEnd('/')
            val resolved = if (norm.startsWith("/")) {
                runCatching { File(norm).canonicalPath }.getOrDefault(norm).replace('\\', '/')
            } else {
                runCatching { File(rootNorm, norm).canonicalPath }.getOrDefault("$rootNorm/$norm").replace('\\', '/')
            }
            if (!resolved.startsWith("$rootNorm/") && resolved != rootNorm) {
                return Verdict.Deny("cap_outside_workspace", "Path escapes workspace root ($rootNorm): $rawPath")
            }
        }
        if (write && profile == CapabilityProfile.REVIEWER) {
            return Verdict.Deny("cap_reviewer_readonly", "Reviewer profile is read-only; cannot write $rawPath.")
        }
        if (write && profile == CapabilityProfile.DEPLOY) {
            val allowedDeploy = normLower.contains("/fastlane/") || normLower.contains("/.github/") || normLower.startsWith("fastlane/") || normLower.startsWith(".github/")
            if (!allowedDeploy) {
                return Verdict.RequireApproval(
                    riskLevel = RiskLevel.MEDIUM,
                    summary = "Deploy profile writing outside fastlane/.github: $rawPath",
                    impactPreview = listOf("target=$rawPath"),
                    requireBiometric = false
                )
            }
        }
        return null
    }

    private fun checkGit(subcommand: String, args: List<String>, profile: CapabilityProfile): Verdict? {
        val sub = subcommand.trim().lowercase(Locale.US)
        val forcePush = sub == "push" && args.any { it == "--force" || it == "-f" || it.startsWith("--force-with-lease") }
        return when (profile) {
            CapabilityProfile.REVIEWER -> if (sub !in REVIEWER_GIT_ALLOWED) {
                Verdict.Deny("cap_reviewer_git_readonly", "Reviewer profile allows only read-only git ops (denied: git $sub).")
            } else null
            CapabilityProfile.BUILDER -> if (sub == "push" || sub == "tag") {
                Verdict.RequireApproval(
                    riskLevel = if (forcePush) RiskLevel.HIGH else RiskLevel.MEDIUM,
                    summary = "Builder profile requests git $sub ${args.joinToString(" ")}".trim(),
                    impactPreview = listOf("git $sub ${args.joinToString(" ")}"),
                    requireBiometric = forcePush
                )
            } else if (sub !in BUILDER_GIT_ALLOWED) {
                Verdict.RequireApproval(RiskLevel.MEDIUM, "git $sub requires approval in Builder profile.")
            } else null
            CapabilityProfile.DEPLOY -> if (sub == "push" || sub == "tag") {
                Verdict.RequireApproval(
                    riskLevel = RiskLevel.HIGH,
                    summary = "Deploy profile git $sub (biometric gated)",
                    impactPreview = listOf("git $sub ${args.joinToString(" ")}"),
                    requireBiometric = true
                )
            } else null
            CapabilityProfile.UNRESTRICTED -> null
        }
    }

    private fun checkMcp(server: String, method: String, profile: CapabilityProfile): Verdict? {
        if (profile != CapabilityProfile.REVIEWER) return null
        val m = method.trim().lowercase(Locale.US)
        val isReadOnly = READ_ONLY_MCP_PREFIXES.any { m.startsWith(it) }
        return if (!isReadOnly) {
            Verdict.Deny("cap_reviewer_mcp_write", "Reviewer profile blocked mutating MCP call $server.$method.")
        } else null
    }

    /** Removes sensitive API keys/tokens from child process env unless explicitly allowlisted. */
    fun scrubEnv(env: Map<String, String>, passthrough: Set<String> = emptySet()): Map<String, String> =
        env.filterKeys { k -> k !in SENSITIVE_ENV_KEYS || k in passthrough }
}
