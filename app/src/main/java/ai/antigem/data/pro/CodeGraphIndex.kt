package ai.antigem.data.pro

import java.io.File

/**
 * Lightweight local code-graph indexer inspired by `Graphicle` (no external DB or GPU).
 *
 * Indexes Kotlin/Java/Python/JS/TS/Rust declarations and cross-file references into a compact
 * in-memory symbol map so coding agents answer "where is X defined / used?" with exact
 * `file:line` hits instead of grepping blindly every turn.
 */
object CodeGraphIndex {

    data class SymbolHit(
        val symbol: String,
        val kind: String,
        val file: String,
        val line: Int
    )

    data class Snapshot(
        val rootPath: String,
        val filesIndexed: Int,
        val symbols: Map<String, List<SymbolHit>>,
        val builtAtMs: Long
    )

    private val SUPPORTED_EXT = setOf("kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "rs", "go")
    private val SKIP_DIRS = setOf(".git", "build", "target", "node_modules", ".gradle", ".idea", "dist")

    private val DEF_PATTERNS = listOf(
        "class" to Regex("""^\s*(?:public|private|internal|protected|open|abstract|data|sealed|enum|export|default|pub)?\s*(?:class|interface|object|struct|enum|trait|type)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
        "fn" to Regex("""^\s*(?:public|private|internal|protected|override|suspend|async|export|pub)?\s*(?:fun|def|fn|function)\s+([A-Za-z_][A-Za-z0-9_]*)""")
    )

    @Volatile private var latest: Snapshot? = null

    /** Indexes source files under [rootDir] with strict file/depth bounds for mobile CPU safety. */
    fun indexDir(
        rootDir: File,
        maxFiles: Int = 500,
        maxFileBytes: Long = 256_000L
    ): Snapshot {
        val safeMaxFiles = maxFiles.coerceIn(1, 2_000)
        val out = LinkedHashMap<String, MutableList<SymbolHit>>()
        var fileCount = 0

        if (rootDir.isDirectory) {
            val nativeTsv = AntiproRustCore.indexCodeDirOrNull(rootDir.absolutePath, safeMaxFiles, maxFileBytes)
            if (nativeTsv != null) {
                for (line in nativeTsv.lineSequence()) {
                    if (line.isEmpty()) continue
                    if (line.startsWith("FILES\t")) {
                        fileCount = line.substring(6).toIntOrNull() ?: fileCount
                        continue
                    }
                    val parts = line.split('\t')
                    if (parts.size < 4) continue
                    val name = parts[0]
                    val kind = parts[1]
                    val rel = parts[2]
                    val lineNo = parts[3].toIntOrNull() ?: continue
                    val key = name.lowercase()
                    val list = out.getOrPut(key) { ArrayList(2) }
                    if (list.size < 16) {
                        list.add(SymbolHit(symbol = name, kind = kind, file = rel, line = lineNo))
                    }
                }
            } else {
                val rootPath = rootDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
                val stack = ArrayDeque<File>()
                stack.add(rootDir)
                while (stack.isNotEmpty() && fileCount < safeMaxFiles) {
                    val dir = stack.removeLast()
                    val children = dir.listFiles() ?: continue
                    for (child in children) {
                        if (child.isDirectory) {
                            if (child.name !in SKIP_DIRS) stack.add(child)
                        } else if (child.isFile && child.extension.lowercase() in SUPPORTED_EXT) {
                            if (child.length() > maxFileBytes || child.length() == 0L) continue
                            val rel = child.canonicalPath.removePrefix(rootPath)
                            extractSymbols(child, rel, out)
                            fileCount++
                            if (fileCount >= safeMaxFiles) break
                        }
                    }
                }
            }
        }

        val snap = Snapshot(
            rootPath = rootDir.absolutePath,
            filesIndexed = fileCount,
            symbols = out,
            builtAtMs = System.currentTimeMillis()
        )
        latest = snap
        return snap
    }

    private fun extractSymbols(file: File, relPath: String, out: MutableMap<String, MutableList<SymbolHit>>) {
        try {
            var lineNo = 0
            file.forEachLine(Charsets.UTF_8) { line ->
                lineNo++
                if (line.length > 400) return@forEachLine
                for ((kind, regex) in DEF_PATTERNS) {
                    val m = regex.find(line) ?: continue
                    val name = m.groupValues[1]
                    val key = name.lowercase()
                    val list = out.getOrPut(key) { ArrayList(2) }
                    if (list.size < 16) {
                        list.add(SymbolHit(symbol = name, kind = kind, file = relPath, line = lineNo))
                    }
                    break
                }
            }
        } catch (_: Exception) {
            // Skip unreadable or binary files safely.
        }
    }

    /** Persists a [Snapshot] to [cacheFile] as compact TSV so project reopen skips full rescanning. */
    fun saveCache(cacheFile: File, snapshot: Snapshot? = latest): Boolean {
        val snap = snapshot ?: return false
        return runCatching {
            cacheFile.parentFile?.mkdirs()
            val sb = StringBuilder(4096)
            sb.append("META\t").append(snap.rootPath.replace('\t', ' '))
                .append('\t').append(snap.filesIndexed)
                .append('\t').append(snap.builtAtMs).append('\n')
            for ((_, hits) in snap.symbols) {
                for (h in hits) {
                    sb.append(h.symbol).append('\t')
                        .append(h.kind).append('\t')
                        .append(h.file.replace('\t', ' ')).append('\t')
                        .append(h.line).append('\n')
                }
            }
            cacheFile.writeText(sb.toString(), Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }

    /** Loads a previously saved [Snapshot] if it exists and is newer than [maxAgeMs]. */
    fun loadCache(cacheFile: File, maxAgeMs: Long = 3_600_000L, nowMs: Long = System.currentTimeMillis()): Snapshot? {
        if (!cacheFile.isFile) return null
        return runCatching {
            val out = LinkedHashMap<String, MutableList<SymbolHit>>()
            var rootPath = ""
            var filesIndexed = 0
            var builtAtMs = 0L
            cacheFile.forEachLine(Charsets.UTF_8) { line ->
                if (line.isEmpty()) return@forEachLine
                val parts = line.split('\t')
                if (line.startsWith("META\t") && parts.size >= 4) {
                    rootPath = parts[1]
                    filesIndexed = parts[2].toIntOrNull() ?: 0
                    builtAtMs = parts[3].toLongOrNull() ?: 0L
                } else if (parts.size >= 4) {
                    val name = parts[0]
                    val kind = parts[1]
                    val rel = parts[2]
                    val lineNo = parts[3].toIntOrNull() ?: return@forEachLine
                    val key = name.lowercase()
                    val list = out.getOrPut(key) { ArrayList(2) }
                    if (list.size < 16) list.add(SymbolHit(name, kind, rel, lineNo))
                }
            }
            if (rootPath.isEmpty() || builtAtMs <= 0L) return null
            if (maxAgeMs > 0L && (nowMs - builtAtMs) > maxAgeMs) return null
            Snapshot(rootPath, filesIndexed, out, builtAtMs).also { latest = it }
        }.getOrNull()
    }

    /** Queries the latest indexed graph (case-insensitive exact first, then prefix/substring). */
    fun query(symbol: String, limit: Int = 12, snapshot: Snapshot? = latest): List<SymbolHit> {
        val snap = snapshot ?: return emptyList()
        val needle = symbol.trim().lowercase()
        if (needle.isEmpty()) return emptyList()
        val cap = limit.coerceIn(1, 50)

        snap.symbols[needle]?.let { if (it.isNotEmpty()) return it.take(cap) }

        val matches = ArrayList<SymbolHit>(cap)
        for ((k, hits) in snap.symbols) {
            if (k.startsWith(needle) || k.contains(needle)) {
                for (h in hits) {
                    matches.add(h)
                    if (matches.size >= cap) return matches
                }
            }
        }
        return matches
    }

    fun formatCompact(hits: List<SymbolHit>): String {
        if (hits.isEmpty()) return "No symbol matches found."
        return hits.joinToString("\n") { "${it.kind} ${it.symbol} -> ${it.file}:${it.line}" }
    }

    fun statusLine(): String {
        val s = latest ?: return "CodeGraph: not indexed yet"
        return "CodeGraph: ${s.symbols.size} symbols (${s.filesIndexed} files)"
    }
}
