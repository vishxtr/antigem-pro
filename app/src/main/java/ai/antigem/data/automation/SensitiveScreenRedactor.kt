package ai.antigem.data.automation

/**
 * Redacts sensitive values (password fields, OTP codes, payment card digits, API bearer tokens)
 * before accessibility text or diffs are sent to any cloud LLM.
 */
object SensitiveScreenRedactor {

    private val otpPattern = Regex("""(?i)\b(otp|one[- ]time|verification|passcode|pin)\b([^\n]{0,24}?)\b(\d{4,8})\b""")
    private val cardPattern = Regex("""\b(?:\d[ -]*?){13,19}\b""")
    private val bearerPattern = Regex("""(?i)\b(bearer|token|api[_-]?key|secret)\s*[:=]\s*[A-Za-z0-9._\-]{12,}""")

    fun redactText(input: String, isPassword: Boolean = false): String {
        if (isPassword) return "••••••"
        if (input.isEmpty()) return input
        ai.antigem.data.pro.AntiproRustCore.redactSensitiveOrNull(input)?.let { return it }
        return redactKotlin(input)
    }

    internal fun redactKotlin(input: String): String {
        var out = otpPattern.replace(input) { mr ->
            "${mr.groupValues[1]}${mr.groupValues[2]}[OTP_REDACTED]"
        }
        out = bearerPattern.replace(out) { mr -> "${mr.groupValues[1]}=[SECRET_REDACTED]" }
        out = cardPattern.replace(out) { mr ->
            val digits = mr.value.filter { it.isDigit() }
            if (digits.length in 13..19) "[CARD_REDACTED_${digits.takeLast(4)}]" else mr.value
        }
        return out
    }
}
