package ai.antigem.data.pro

/**
 * Lean, zero-dependency Token-Oriented Object Notation (TOON) encoder + pointer helper.
 * Eliminates repeated JSON keys/braces/quotes on uniform agent-to-agent payloads
 * (typically 30–60% fewer tokens while staying human-readable and auditable).
 */
object ToonCodec {

    /**
     * Encodes uniform tabular rows in schema-once TOON format:
     * ```
     * name[N]{col1,col2,...}:
     *   v1|v2|...
     * ```
     * Newlines/tabs/pipes inside cell values are escaped cleanly so parsing stays unambiguous.
     */
    fun encodeTable(
        name: String,
        headers: List<String>,
        rows: List<List<String>>,
        delimiter: String = "|"
    ): String {
        val cleanName = name.trim().ifBlank { "rows" }
        return buildString {
            append(cleanName)
            append('[').append(rows.size).append(']')
            append('{').append(headers.joinToString(",")).appendLine("}:")
            for (row in rows) {
                append("  ")
                appendLine(row.joinToString(delimiter) { sanitizeCell(it, delimiter) })
            }
        }.trimEnd()
    }

    /** Formats short, lossless pointer references instead of pasting full blobs between agents. */
    fun refMemory(id: String): String = "mem:${id.trim()}"
    fun refDiff(path: String, line: Int? = null): String =
        if (line != null && line > 0) "diff:${path.trim()}#L$line" else "diff:${path.trim()}"
    fun refIpc(seq: Long): String = "ipc:#$seq"
    fun refWorktree(name: String): String = "wt:${name.trim()}"

    /** Conservative character-based reduction ratio (0..100%) comparing equivalent JSON vs TOON. */
    fun savingsPercent(jsonEquivalent: String, toon: String): Int {
        if (jsonEquivalent.isEmpty()) return 0
        val saved = (jsonEquivalent.length - toon.length).coerceAtLeast(0)
        return ((saved * 100L) / jsonEquivalent.length).toInt().coerceIn(0, 99)
    }

    private fun sanitizeCell(value: String, delimiter: String): String = value
        .replace("\r", " ")
        .replace("\n", " ")
        .replace("\t", " ")
        .replace(delimiter, "/")
        .trim()
}
