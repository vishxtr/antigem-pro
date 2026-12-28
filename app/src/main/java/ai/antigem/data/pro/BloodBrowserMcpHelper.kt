package ai.antigem.data.pro

import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Safety guard & MCP configuration helper for optional `context-dot-dev/blood-browser`
 * (26 MB arm64 headless browser). Because Blood Browser is pre-alpha with an unaudited TLS
 * stack, it is restricted strictly to public, read-only documentation/research URLs —
 * never banking, payments, logins, localhost, or private LAN addresses.
 *
 * When installed at `~/.agents/models/bin/blood-browser`, it becomes the default fast
 * read-only public-docs fetcher (auto-registered to `~/.agents/mcp/blood-browser.json`)
 * with automatic fallback when absent.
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
            if (a == 100 && b in 64..127) return true // RFC 6598 CGNAT / Tailscale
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

    fun defaultBinaryFile(homeDir: File): File = File(homeDir, ".agents/models/bin/blood-browser")

    fun defaultConfigFile(homeDir: File): File = File(homeDir, ".agents/mcp/blood-browser.json")

    fun isBinaryInstalled(homeDir: File): Boolean {
        val bin = defaultBinaryFile(homeDir)
        return bin.isFile && bin.length() >= 1_024L
    }

    fun statusLine(homeDir: File): String =
        if (isBinaryInstalled(homeDir)) {
            "Blood: default (public docs)"
        } else {
            "Blood: fallback active (optional 26 MB bin)"
        }

    fun buildMarkdownFetchArgs(binaryPath: String, url: String): List<String>? {
        if (!isSafePublicUrl(url)) return null
        return listOf(binaryPath, "markdown", url.trim())
    }

    fun buildMcpConfigJson(binaryPath: String): String =
        """{"mcpServers":{"blood-browser":{"command":"${binaryPath.replace("\"", "\\\"")}","args":["mcp"]}}}"""

    /**
     * Auto-writes `~/.agents/mcp/blood-browser.json` atomically when the optional binary exists.
     * Returns `false` if the binary is missing so agents never receive a broken MCP descriptor.
     */
    fun ensureDefaultMcpConfig(homeDir: File): Boolean {
        if (!isBinaryInstalled(homeDir)) return false
        val bin = defaultBinaryFile(homeDir)
        val cfg = defaultConfigFile(homeDir)
        return runCatching {
            cfg.parentFile?.mkdirs()
            val content = buildMcpConfigJson(bin.absolutePath)
            val tmp = File(cfg.parentFile, "${cfg.name}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(cfg)) {
                cfg.writeText(content)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * URL-guarded default public-docs fetch using `blood-browser markdown <url>`.
     * Falls back cleanly with `BINARY_MISSING` when the optional binary is absent.
     */
    fun fetchPublicMarkdown(
        homeDir: File,
        url: String,
        timeoutSec: Long = 15L,
        maxChars: Int = 8_000
    ): Pair<Boolean, String> {
        if (!isSafePublicUrl(url)) {
            return false to "BLOCKED_UNSAFE_URL"
        }
        val bin = defaultBinaryFile(homeDir)
        if (!isBinaryInstalled(homeDir)) {
            return false to "BINARY_MISSING: install arm64 blood-browser at ${bin.absolutePath}"
        }
        val args = buildMarkdownFetchArgs(bin.absolutePath, url) ?: return false to "BLOCKED_UNSAFE_URL"
        return runCatching {
            val proc = ProcessBuilder(args).redirectErrorStream(true).start()
            val outBuf = java.io.ByteArrayOutputStream()
            val reader = Thread({
                runCatching {
                    val buf = ByteArray(8 * 1024)
                    val maxRead = (maxChars.coerceAtLeast(200) * 4).coerceAtMost(256 * 1024)
                    var total = 0
                    proc.inputStream.use { inp ->
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            if (total < maxRead) {
                                val take = minOf(n, maxRead - total)
                                outBuf.write(buf, 0, take)
                                total += take
                            }
                        }
                    }
                }
            }, "blood-fetch-reader").apply { isDaemon = true; start() }
            val finished = proc.waitFor(timeoutSec.coerceIn(1L, 60L), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(250L)
                return false to "TIMEOUT after ${timeoutSec.coerceIn(1L, 60L)}s"
            }
            reader.join(500L)
            val raw = outBuf.toString(Charsets.UTF_8.name())
            if (proc.exitValue() != 0) {
                return false to "EXIT_${proc.exitValue()}: ${raw.take(300).trim()}"
            }
            val trimmed = ToolOutputTrimmer.trim(raw, maxChars.coerceAtLeast(200))
            true to ToolOutputTrimmer.scanAndRedactOutbound(trimmed)
        }.getOrElse { e ->
            false to "FETCH_ERROR: ${e.message ?: "unknown"}"
        }
    }
}
