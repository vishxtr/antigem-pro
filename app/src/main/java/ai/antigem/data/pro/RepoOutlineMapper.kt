package ai.antigem.data.pro

import java.io.File

/**
 * Pure-Kotlin symbol/file outline mapper for Kotlin, Java, Python, TypeScript, JS, Go, and Rust.
 * Returns ONLY file paths + top-level declarations + line numbers so agents navigate large repos
 * without reading full files into context (~85-95% fewer tokens).
 */
object RepoOutlineMapper {

    private val allowedExt = setOf("kt", "kts", "java", "py", "ts", "tsx", "js", "jsx", "go", "rs")
    private val skipDirs = setOf(".git", "build", "node_modules", ".gradle", "dist", "target", "__pycache__", ".venv")

    private val declPatterns = listOf(
        Regex("""^\s*(?:public|private|internal|protected|open|abstract|sealed|data|suspend|override|export|async|pub)*\s*(class|interface|object|enum\s+class|fun|def|function|struct|enum|trait|impl|fn|type)\s+([A-Za-z_][A-Za-z0-9_<>.]*)""")
    )

    fun mapRepo(rootDir: File, filter: String = "", maxFiles: Int = 60, maxSymbolsPerFile: Int = 25): String {
        if (!rootDir.isDirectory) return "Not a directory: ${rootDir.absolutePath}"
        AntiproRustCore.outlineRepoOrNull(rootDir.absolutePath, filter, maxFiles, maxSymbolsPerFile)?.let { return it }
        val lowFilter = filter.trim().lowercase()
        val files = ArrayList<File>()
        fun walk(dir: File, depth: Int) {
            if (depth > 8 || files.size >= maxFiles) return
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (f in children) {
                if (files.size >= maxFiles) return
                if (f.isDirectory) {
                    if (f.name !in skipDirs) walk(f, depth + 1)
                } else if (f.extension.lowercase() in allowedExt) {
                    if (lowFilter.isEmpty() || f.path.lowercase().contains(lowFilter)) {
                        files.add(f)
                    }
                }
            }
        }
        walk(rootDir, 0)
        if (files.isEmpty()) return "No matching source files found under ${rootDir.name}."

        return buildString {
            appendLine("Repo Outline (${files.size} file(s)):")
            for (f in files) {
                val rel = runCatching { f.relativeTo(rootDir).path }.getOrDefault(f.name)
                appendLine(rel)
                val rawText = runCatching { f.readText() }.getOrDefault("")
                val rustOutline = AntiproRustCore.outlineCodeOrNull(rawText, maxSymbolsPerFile)
                if (rustOutline != null) {
                    append(rustOutline)
                    continue
                }
                val lines = rawText.lines()
                var count = 0
                for ((idx, line) in lines.withIndex()) {
                    if (count >= maxSymbolsPerFile) { appendLine("  …"); break }
                    for (pat in declPatterns) {
                        val m = pat.find(line) ?: continue
                        append("  L").append(idx + 1).append(": ").append(m.groupValues[1]).append(' ').append(m.groupValues[2]).append('\n')
                        count++
                        break
                    }
                }
            }
        }.trimEnd()
    }
}
