package ai.antigem.data.ipc

/**
 * Pure-Kotlin build/test log compressor that extracts only error/failure lines
 * and file:line pointers so agents debug builds with ~90% fewer tokens.
 */
object BuildDigest {
    private val importantPattern = Regex(
        """(?i)(\be:\s|error:|exception|failed|failure|fatal:|unresolved reference|syntaxerror|typeerror|assertionerror|caused by:|at\s+[\w.$]+\([\w.]+:\d+\)|BUILD\s+(SUCCESSFUL|FAILED)|\d+\s+tests?\s+completed)"""
    )

    fun digest(rawLog: String, maxLines: Int = 35): String {
        if (rawLog.isBlank()) return "(empty output)"
        ai.antigem.data.pro.AntiproRustCore.digestBuildLogOrNull(rawLog, maxLines)?.let { return it }
        return digestKotlin(rawLog, maxLines)
    }

    internal fun digestKotlin(rawLog: String, maxLines: Int = 35): String {
        val lines = rawLog.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        val hits = lines.filter { importantPattern.containsMatchIn(it) }
        val selected = if (hits.isNotEmpty()) hits.takeLast(maxLines) else lines.takeLast(12)
        return buildString {
            appendLine("Digest (${selected.size}/${lines.size} lines):")
            selected.forEach { appendLine(it.take(220)) }
        }.trimEnd()
    }
}
