package ai.antigem.data.pro

import java.net.URI

/**
 * Safety guard & MCP configuration helper for optional `context-dot-dev/blood-browser`
 * (26 MB arm64 headless browser). Because Blood Browser is pre-alpha with an unaudited TLS
 * stack, it is restricted strictly to public, read-only documentation/research URLs —
 * never banking, payments, logins, localhost, or private LAN addresses.
 */
object BloodBrowserMcpHelper {

    private val BLOCKED_HOST_KEYWORDS = listOf(
        "localhost", "login", "signin", "oauth", "accounts.", "bank", "netbanking",
        "hdfc", "icici", "sbi", "axisbank", "kotak", "paytm", "phonepe", "gpay",
        "razorpay", "stripe", "upi", "paypal", "wallet"
    )
    private val BLOCKED_PATH_SEGMENTS = listOf("/login", "/signin", "/oauth", "/checkout", "/pay/")

    private fun isPrivateOrLoopbackHost(host: String): Boolean {
        val h = host.removeSurrounding("[", "]").lowercase()
        if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1" ||
            h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:")
        ) return true
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
        }
        return false
    }

    fun isSafePublicUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "https" && scheme != "http") return false
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        if (isPrivateOrLoopbackHost(host)) return false
        if (BLOCKED_HOST_KEYWORDS.any { host.contains(it) }) return false
        val path = uri.path.orEmpty().lowercase()
        if (BLOCKED_PATH_SEGMENTS.any { path.contains(it) }) return false
        return true
    }

    fun buildMarkdownFetchArgs(binaryPath: String, url: String): List<String>? {
        if (!isSafePublicUrl(url)) return null
        return listOf(binaryPath, "markdown", url.trim())
    }

    fun buildMcpConfigJson(binaryPath: String): String =
        """{"mcpServers":{"blood-browser":{"command":"${binaryPath.replace("\"", "\\\"")}","args":["mcp"]}}}"""
}
