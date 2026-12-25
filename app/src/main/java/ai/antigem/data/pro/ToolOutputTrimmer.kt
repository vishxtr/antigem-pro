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
