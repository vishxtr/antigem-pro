package ai.antigem.data.pro

import java.io.File

/**
 * Helper for using `uv` (Astral's fast Rust Python package/project manager) instead of slow `pip`
 * inside local Termux / agent workflows on Android ARM64.
 */
object UvEnvHelper {

    const val INSTALL_CMD = "curl -LsSf https://astral.sh/uv/install.sh | sh"

    fun candidateBinaries(homeDir: File): List<File> = listOf(
        File(homeDir, ".local/bin/uv"),
        File(homeDir, ".cargo/bin/uv"),
        File(homeDir, ".agents/models/bin/uv")
    )

    fun findInstalledBinary(homeDir: File): File? =
        candidateBinaries(homeDir).firstOrNull { it.isFile && it.canExecute() }

    fun isInstalled(homeDir: File): Boolean = findInstalledBinary(homeDir) != null

    /**
     * Rewrites simple `pip install ...` / `pip3 install ...` commands to `uv pip install ...`
     * when `uv` is available; leaves complex or already-uv commands untouched.
     */
    fun rewritePipCommand(cmd: String, uvAvailable: Boolean): String {
        if (!uvAvailable) return cmd
        val trimmed = cmd.trim()
        return when {
            trimmed.startsWith("uv ") -> trimmed
            trimmed.startsWith("pip3 install ") -> "uv pip install " + trimmed.removePrefix("pip3 install ")
            trimmed.startsWith("pip install ") -> "uv pip install " + trimmed.removePrefix("pip install ")
            trimmed.startsWith("python3 -m pip install ") -> "uv pip install " + trimmed.removePrefix("python3 -m pip install ")
            trimmed.startsWith("python -m pip install ") -> "uv pip install " + trimmed.removePrefix("python -m pip install ")
            else -> cmd
        }
    }

    fun statusLine(homeDir: File): String =
        if (isInstalled(homeDir)) "uv: installed (fast Python)" else "uv: not installed (replaces slow pip)"
}
