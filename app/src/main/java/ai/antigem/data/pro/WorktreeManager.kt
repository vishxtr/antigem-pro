package ai.antigem.data.pro

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Lightweight `git worktree` manager enabling parallel multi-agent Team editing on isolated
 * branches/folders under `<repo>/.worktrees/<name>` with zero file collisions.
 */
object WorktreeManager {

    fun sanitizeName(raw: String): String =
        raw.trim().lowercase().replace(Regex("""[^a-z0-9_\-]"""), "_").trim('_').take(40).ifBlank { "task" }

    fun create(repoDir: File, name: String): Pair<Int, String> {
        if (!File(repoDir, ".git").exists()) return -1 to "Not a git repository: ${repoDir.absolutePath}"
        val clean = sanitizeName(name)
        val wtDir = File(repoDir, ".worktrees/$clean")
        val branch = "antipro/$clean"
        wtDir.parentFile?.mkdirs()
        return runGit(repoDir, listOf("git", "worktree", "add", "-b", branch, wtDir.absolutePath))
            .let { (code, out) -> code to if (code == 0) "Created worktree $wtDir on branch $branch\n$out".trim() else out }
    }

    fun list(repoDir: File): Pair<Int, String> {
        if (!File(repoDir, ".git").exists()) return -1 to "Not a git repository: ${repoDir.absolutePath}"
        return runGit(repoDir, listOf("git", "worktree", "list"))
    }

    fun remove(repoDir: File, name: String, force: Boolean = false): Pair<Int, String> {
        if (!File(repoDir, ".git").exists()) return -1 to "Not a git repository: ${repoDir.absolutePath}"
        val clean = sanitizeName(name)
        val wtDir = File(repoDir, ".worktrees/$clean")
        val cmd = if (force) listOf("git", "worktree", "remove", "--force", wtDir.absolutePath)
        else listOf("git", "worktree", "remove", wtDir.absolutePath)
        return runGit(repoDir, cmd)
    }

    private fun runGit(dir: File, cmd: List<String>): Pair<Int, String> = runCatching {
        val proc = ProcessBuilder(cmd).directory(dir).redirectErrorStream(true).start()
        val ok = proc.waitFor(20, TimeUnit.SECONDS)
        if (!ok) { proc.destroyForcibly(); return@runCatching -2 to "git worktree timed out" }
        proc.exitValue() to proc.inputStream.bufferedReader().readText().trim().take(2_000)
    }.getOrElse { -3 to (it.message ?: "git worktree error") }
}
