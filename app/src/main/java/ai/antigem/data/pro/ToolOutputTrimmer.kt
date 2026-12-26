package ai.antigem.data.pro

/**
 * Token-diet output trimmer and outbound secret/PII scanner.
 * Routes through native Rust (`libantipro_core.so`, 16KB aligned) with automatic
 * pure-Kotlin fallback so JVM tests and non-arm64 hosts behave identically.
 */
object ToolOutputTrimmer {

    private val KEY_PREFIX_REGEX = Regex("""(?:sk-|ghp_|gho_|ghu_|AIza|AKIA|xoxb-|xoxp-|eyJ)[A-Za-z0-9_\-\.]{12,}""")
    private val AADHAAR_REGEX = Regex("""\b\d{4}[ -]?\d{4}[ -]?\d{4}\b""")
    private val IMPORTANT_TOKENS = arrayOf(
        "e: ", "error:", "exception", "failed", "failure", "fatal:",
        "unresolved reference", "syntaxerror", "typeerror", "assertionerror",
        "caused by:", "build successful", "build failed", "tests completed"
    )

    fun trim(raw: String, maxChars: Int = 24_000): String {
        if (raw.length <= maxChars.coerceAtLeast(256)) return raw
        AntiproRustCore.trimToolOutputOrNull(raw, maxChars)?.let { return it }
        return trimKotlin(raw, maxChars)
    }

    fun trimKotlin(raw: String, maxChars: Int = 24_000): String {
        val limit = maxChars.coerceAtLeast(256)
        if (raw.length <= limit) return raw
        val lines = raw.lines()
        if (lines.size <= 12) {
            return raw.take(limit) + "\n…[trimmed ${raw.length - limit} chars]"
        }
        val headCount = (lines.size / 6).coerceIn(4, 15)
        val tailCount = (lines.size / 6).coerceIn(6, 20)
        val middleEnd = (lines.size - tailCount).coerceAtLeast(headCount)

        val out = StringBuilder(limit + 256)
        for (i in 0 until headCount) out.appendLine(lines[i])

        var errorHits = 0
        var skipped = 0
        val middle = StringBuilder()
        for (i in headCount until middleEnd) {
            val l = lines[i]
            val low = l.lowercase()
            val important = IMPORTANT_TOKENS.any { low.contains(it) }
            if (important && errorHits < 40 && middle.length < limit / 2) {
                middle.appendLine(l)
                errorHits++
            } else {
                skipped++
            }
        }
        if (skipped > 0) {
            out.appendLine("…[trimmed $skipped lines, kept $errorHits error/status lines]…")
        }
        out.append(middle)
        for (i in middleEnd until lines.size) out.appendLine(lines[i])

        return if (out.length > limit) {
            out.substring(0, limit).trimEnd() + "\n…[capped]"
        } else {
            out.toString().trimEnd()
        }
    }

    data class RtkStats(
        val savedBytes: Long = 0L,
        val commandsCompressed: Long = 0L
    ) {
        val estimatedTokensSaved: Long get() = savedBytes / 4L
    }

    private val _totalSavedBytes = java.util.concurrent.atomic.AtomicLong(0L)
    private val _commandsCompressed = java.util.concurrent.atomic.AtomicLong(0L)
    private val _stats = kotlinx.coroutines.flow.MutableStateFlow(RtkStats())
    val stats: kotlinx.coroutines.flow.StateFlow<RtkStats> = _stats

    fun totalSavedBytes(): Long = _totalSavedBytes.get()
    fun commandsCompressed(): Long = _commandsCompressed.get()
    fun estimatedTokensSaved(): Long = _totalSavedBytes.get() / 4L
    fun resetSavingsStats() {
        _totalSavedBytes.set(0L)
        _commandsCompressed.set(0L)
        _stats.value = RtkStats()
    }

    /**
     * RTK-style command-aware CLI output compressor. Uses Rust `libantipro_core.so` when loaded
     * and falls back to a mirror pure-Kotlin implementation for JVM tests.
     */
    fun compressCommandOutput(command: String, raw: String, maxChars: Int = 16_000): String {
        if (raw.isBlank()) return ""
        val result = AntiproRustCore.compressCommandOutputOrNull(command, raw, maxChars)
            ?: compressCommandOutputKotlin(command, raw, maxChars)
        val rawBytes = raw.toByteArray(Charsets.UTF_8).size.toLong()
        val resultBytes = result.toByteArray(Charsets.UTF_8).size.toLong()
        val saved = (rawBytes - resultBytes).coerceAtLeast(0L)
        if (saved > 0L) {
            val total = _totalSavedBytes.addAndGet(saved)
            val count = _commandsCompressed.incrementAndGet()
            _stats.value = RtkStats(savedBytes = total, commandsCompressed = count)
        }
        return result
    }

    fun compressCommandOutputKotlin(command: String, raw: String, maxChars: Int = 16_000): String {
        if (raw.isBlank()) return ""
        val limit = maxChars.coerceAtLeast(256)
        val cmd = command.trim().lowercase()
        val out = when {
            cmd.startsWith("git status") -> raw.lineSequence()
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() &&
                        !it.startsWith("(use \"git ") &&
                        !it.startsWith("no changes added to commit") &&
                        !it.startsWith("Changes ") &&
                        !it.startsWith("Untracked files:") &&
                        !it.startsWith("Your branch is")
                }
                .take(80)
                .joinToString("\n")
                .ifBlank { "clean" }

            cmd.startsWith("grep ") || cmd == "grep" || cmd.startsWith("rg ") || cmd == "rg" -> {
                val counts = HashMap<String, Int>()
                var collapsed = 0
                val kept = ArrayList<String>()
                for (line in raw.lineSequence()) {
                    val t = line.trimEnd()
                    if (t.isEmpty()) continue
                    val file = t.substringBefore(':')
                    val n = counts.getOrDefault(file, 0)
                    if (n < 4) {
                        counts[file] = n + 1
                        kept.add(t)
                    } else {
                        collapsed++
                    }
                }
                buildString {
                    kept.forEach { appendLine(it) }
                    if (collapsed > 0) append("…[$collapsed extra match(es) collapsed]")
                }.trimEnd()
            }

            cmd.contains("gradle") || cmd.startsWith("cargo ") || cmd.startsWith("npm ") ||
                cmd.startsWith("pnpm ") || cmd.startsWith("pytest") || cmd.startsWith("tsc") -> {
                val important = ArrayList<String>()
                var dropped = 0
                for (line in raw.lineSequence()) {
                    val t = line.trim()
                    if (t.isEmpty()) continue
                    val low = t.lowercase()
                    if (IMPORTANT_TOKENS.any { low.contains(it) } || low.contains("warning:") || low.contains("w: ")) {
                        important.add(line.trimEnd())
                    } else {
                        dropped++
                    }
                }
                if (important.isEmpty()) trimKotlin(raw, limit)
                else buildString {
                    appendLine("[rtk: kept ${important.size} signal line(s), dropped $dropped noise line(s)]")
                    important.forEach { appendLine(it) }
                }.trimEnd()
            }

            else -> raw
        }
        return if (out.length <= limit) out else trimKotlin(out, limit)
    }

    fun scanAndRedactOutbound(input: String): String {
        if (input.isEmpty()) return ""
        AntiproRustCore.scanAndRedactOutboundOrNull(input)?.let { return it }
        return scanAndRedactOutboundKotlin(input)
    }

    fun scanAndRedactOutboundKotlin(input: String): String {
        var out = KEY_PREFIX_REGEX.replace(input, "[KEY_REDACTED]")
        val lower = out.lowercase()
        if (lower.contains("aadhaar") || lower.contains("aadhar") || lower.contains("uid")) {
            out = AADHAAR_REGEX.replace(out, "[AADHAAR_REDACTED]")
        }
        return out
    }
}
