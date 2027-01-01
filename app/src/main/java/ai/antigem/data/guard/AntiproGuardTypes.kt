package ai.antigem.data.guard

import java.security.MessageDigest
import java.util.Locale

/**
 * Core contract for `antipro-guard` (pure Kotlin, zero Android stubs, 100% JVM-testable).
 * Matches the hardened 4-stage pipeline: Ingress -> CapabilityGuard -> RiskInterceptor -> LoopGuard.
 */
enum class CapabilityProfile(val id: String, val label: String, val accentHex: Long) {
    REVIEWER("reviewer", "Reviewer", 0xFF3B82F6),
    BUILDER("builder", "Builder", 0xFFF59E0B),
    DEPLOY("deploy", "Deploy", 0xFFEF4444),
    UNRESTRICTED("unrestricted", "Unrestricted", 0xFF8B5CF6);

    companion object {
        fun fromId(raw: String?): CapabilityProfile {
            val key = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return entries.firstOrNull { it.id == key } ?: BUILDER
        }
    }
}

enum class RiskLevel(val rank: Int, val label: String) {
    LOW(0, "low"),
    MEDIUM(1, "medium"),
    HIGH(2, "high"),
    CRITICAL(3, "critical")
}

enum class StallPattern(val id: String, val label: String) {
    REPEAT_COMMAND("repeat_command", "Repeated Command Failure"),
    EDIT_THRASH("edit_thrash", "Edit-Verify Thrashing"),
    OSCILLATION("oscillation", "Ping-Pong File Oscillation")
}

sealed class ToolKind {
    /** Preferred: direct exec without a shell interpreter. */
    data class DirectExec(val bin: String, val args: List<String>, val cwd: String) : ToolKind()

    /** Raw shell string inspected segment-by-segment; dynamic indirection escalates to HIGH risk. */
    data class ShellExec(val command: String, val cwd: String) : ToolKind()

    data class FileRead(val path: String) : ToolKind()

    data class FileWrite(val path: String, val bytesLen: Int, val contentHash: String) : ToolKind()

    data class GitOp(val subcommand: String, val args: List<String> = emptyList()) : ToolKind()

    data class McpCall(val server: String, val method: String, val paramsHash: String = "") : ToolKind()

    data class AndroidAuto(val action: String, val targetPkg: String? = null) : ToolKind()
}

data class ToolInvocation(
    val requestId: String,
    val sessionId: String,
    val agentId: String,
    val profileId: CapabilityProfile,
    val workspaceRoot: String,
    val tool: ToolKind
)

data class ToolOutcome(
    val success: Boolean,
    val exitCode: Int? = null,
    /** Short SHA-256 hash of normalized (stdout + stderr) or MCP error payload. */
    val errorHash: String? = null,
    /** True for test/build/lint runs; drives completed FileWrite -> Verify(Fail) cycle tracking. */
    val isVerifier: Boolean = false
)

sealed class Verdict {
    data object Allow : Verdict()

    data class Deny(val code: String, val reason: String) : Verdict()

    data class RequireApproval(
        val riskLevel: RiskLevel,
        val summary: String,
        val impactPreview: List<String> = emptyList(),
        val requireBiometric: Boolean = false
    ) : Verdict()

    data class EscalateStall(
        val pattern: StallPattern,
        val suggestion: String
    ) : Verdict()
}

object GuardHash {
    fun sha256Hex16(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}
