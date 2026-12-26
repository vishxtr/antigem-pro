package ai.antigem.data.pro

import java.io.File

/**
 * Isolated `git worktree` manager for parallel Swarm workers so concurrent coding
 * agents editing the same repository never overwrite each other's working tree.
 */
object SwarmWorktreeManager {

    fun sanitizeId(workerId: String): String =
        workerId.trim().lowercase().replace(Regex("""[^a-z0-9_\-]"""), "_").take(32).ifBlank { "worker" }

    fun worktreePath(repoRoot: File, workerId: String): File =
        File(File(repoRoot, ".worktrees"), "swarm-${sanitizeId(workerId)}")

    fun branchName(workerId: String): String = "swarm/${sanitizeId(workerId)}"

    fun buildAddArgs(repoRoot: File, workerId: String, baseRef: String = "HEAD"): List<String> {
        val dir = worktreePath(repoRoot, workerId)
        val branch = branchName(workerId)
        return listOf("git", "-C", repoRoot.absolutePath, "worktree", "add", "-B", branch, dir.absolutePath, baseRef)
    }

    fun buildRemoveArgs(repoRoot: File, workerId: String): List<String> {
        val dir = worktreePath(repoRoot, workerId)
        return listOf("git", "-C", repoRoot.absolutePath, "worktree", "remove", "--force", dir.absolutePath)
    }
}
