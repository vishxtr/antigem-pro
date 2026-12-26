package ai.antigem.data.pro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Safe, HTTPS-only, atomic downloader for verified public ungated assets listed in
 * [LocalModelRegistry.SPECS]. Never writes partial/corrupt files, checks free storage first,
 * handles `.gz` decompression cleanly, and auto-registers Blood Browser MCP after install.
 */
object OptionalAssetDownloader {

    enum class Phase { IDLE, DOWNLOADING, READY, FAILED }

    data class ItemState(
        val phase: Phase = Phase.IDLE,
        val percent: Int = 0,
        val message: String = ""
    )

    private val _states = MutableStateFlow<Map<String, ItemState>>(emptyMap())
    val states: StateFlow<Map<String, ItemState>> = _states.asStateFlow()

    fun isSafeDownloadUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        return uri.scheme?.lowercase() == "https" && !uri.host.isNullOrBlank()
    }

    fun hasEnoughSpace(homeDir: File, approxSizeMb: Int): Boolean {
        val probe = if (homeDir.exists()) homeDir else homeDir.parentFile ?: return true
        val freeMb = probe.usableSpace / (1024L * 1024L)
        if (freeMb <= 0L) return true // unknown filesystem stats — don't falsely block
        return freeMb >= (approxSizeMb * 2L + 100L)
    }

    private fun update(id: String, state: ItemState) {
        _states.value = _states.value.toMutableMap().apply { put(id, state) }
    }

    fun gunzipToFile(gzFile: File, destFile: File): Long {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        var total = 0L
        GZIPInputStream(FileInputStream(gzFile)).use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    total += n
                }
            }
        }
        if (!tmp.renameTo(destFile)) {
            tmp.copyTo(destFile, overwrite = true)
            tmp.delete()
        }
        return total
    }

    fun downloadOne(homeDir: File, spec: LocalModelRegistry.ModelSpec): Pair<Boolean, String> {
        val urlStr = spec.downloadUrl
        if (!isSafeDownloadUrl(urlStr)) {
            val msg = if (spec.isGated) "Gated license — manual install required" else "No direct public URL configured"
            update(spec.id, ItemState(Phase.FAILED, 0, msg))
            return false to msg
        }
        LocalModelRegistry.ensureDirectories(homeDir)
        val dest = File(homeDir, ".agents/models/${spec.relativePath}")
        if (dest.isFile && dest.length() >= spec.minBytes) {
            if (spec.id == "blood_browser") BloodBrowserMcpHelper.ensureDefaultMcpConfig(homeDir)
            update(spec.id, ItemState(Phase.READY, 100, "Already installed"))
            return true to "Already installed"
        }
        if (!hasEnoughSpace(homeDir, spec.approxSizeMb)) {
            val msg = "Low storage (need ~${spec.approxSizeMb * 2 + 100} MB free)"
            update(spec.id, ItemState(Phase.FAILED, 0, msg))
            return false to msg
        }

        val dlTmp = File(dest.parentFile, "${dest.name}.download.tmp")
        return runCatching {
            update(spec.id, ItemState(Phase.DOWNLOADING, 0, "Connecting…"))
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "AntiGemPro/3.0")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                error("HTTP $code")
            }
            val totalLen = conn.contentLengthLong.coerceAtLeast(0L)
            var readTotal = 0L
            var lastPct = -1
            dest.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                FileOutputStream(dlTmp).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (totalLen > 0L) {
                            val pct = ((readTotal * 100L) / totalLen).toInt().coerceIn(0, 99)
                            if (pct >= lastPct + 5) {
                                lastPct = pct
                                update(spec.id, ItemState(Phase.DOWNLOADING, pct, "${pct}%"))
                            }
                        }
                    }
                }
            }
            conn.disconnect()

            val finalBytes = if (spec.isGzip) {
                val n = gunzipToFile(dlTmp, dest)
                dlTmp.delete()
                n
            } else {
                if (!dlTmp.renameTo(dest)) {
                    dlTmp.copyTo(dest, overwrite = true)
                    dlTmp.delete()
                }
                dest.length()
            }

            if (finalBytes < spec.minBytes) {
                dest.delete()
                error("File too small ($finalBytes B < ${spec.minBytes} B)")
            }
            if (spec.executable) {
                dest.setReadable(true, false)
                dest.setExecutable(true, false)
            }
            if (spec.id == "blood_browser") {
                BloodBrowserMcpHelper.ensureDefaultMcpConfig(homeDir)
            }
            val mb = String.format("%.1f MB", finalBytes / (1024.0 * 1024.0))
            update(spec.id, ItemState(Phase.READY, 100, "Installed ($mb)"))
            true to "Installed ${spec.label} ($mb)"
        }.getOrElse { e ->
            dlTmp.delete()
            val msg = e.message ?: "Download failed"
            update(spec.id, ItemState(Phase.FAILED, 0, msg))
            false to "${spec.label}: $msg"
        }
    }

    /** Downloads all verified public ungated assets sequentially and auto-registers Blood Browser MCP. */
    fun downloadAllVerified(homeDir: File): String {
        LocalModelRegistry.ensureDirectories(homeDir)
        val targets = LocalModelRegistry.SPECS.filter { isSafeDownloadUrl(it.downloadUrl) }
        var okCount = 0
        var failCount = 0
        for (spec in targets) {
            val (ok, _) = downloadOne(homeDir, spec)
            if (ok) okCount++ else failCount++
        }
        return "Setup complete: $okCount/${targets.size} downloaded" + if (failCount > 0) " ($failCount failed)" else ""
    }
}
