package ai.antigem.data.pro

import android.content.Context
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
 * Safe, HTTPS-only, atomic downloader for verified public & optional BYOK-gated assets listed in
 * [LocalModelRegistry.SPECS]. Never writes partial/corrupt files, checks free storage first,
 * handles `.gz` decompression cleanly, attaches HF tokens ONLY to verified Hugging Face hosts,
 * and auto-registers Blood Browser MCP after install.
 */
object OptionalAssetDownloader {

    private const val PREFS = "antipro_hf_vault"
    private const val KEY_HF_TOKEN = "hf_token_enc"

    enum class Phase { IDLE, DOWNLOADING, READY, FAILED }

    data class ItemState(
        val phase: Phase = Phase.IDLE,
        val percent: Int = 0,
        val message: String = "",
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L
    )

    private val _states = MutableStateFlow<Map<String, ItemState>>(emptyMap())
    val states: StateFlow<Map<String, ItemState>> = _states.asStateFlow()

    private val cancelledIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun cancel(id: String) {
        cancelledIds.add(id)
    }

    fun formatBytesMb(bytes: Long): String =
        String.format(java.util.Locale.US, "%.1f MB", bytes.coerceAtLeast(0L) / (1024.0 * 1024.0))

    fun deleteAsset(homeDir: File, spec: LocalModelRegistry.ModelSpec): Boolean {
        val dest = File(homeDir, ".agents/models/${spec.relativePath}")
        val tmp = File(dest.parentFile, "${dest.name}.download.tmp")
        tmp.delete()
        val deleted = !dest.exists() || dest.delete()
        if (deleted) {
            update(spec.id, ItemState(Phase.IDLE, 0, "Removed"))
        }
        return deleted
    }

    /** Lightweight HEAD check against Hugging Face to verify token + gated license access. */
    fun testHfToken(token: String?): Pair<Boolean, String> {
        val clean = token?.trim().orEmpty()
        if (clean.isEmpty()) return false to "Enter a read-only HF token first"
        val testUrl = "https://huggingface.co/neuphonic/neutts-mini-1/resolve/main/neutts-backbone-q8_0.gguf"
        if (!isHuggingFaceHost(testUrl)) return false to "Invalid HF endpoint"
        return runCatching {
            val conn = (URL(testUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", "AntiGemPro/3.0")
                setRequestProperty("Authorization", "Bearer $clean")
            }
            val code = conn.responseCode
            conn.disconnect()
            when (code) {
                in 200..299 -> true to "HF token valid (NeuTTS Mini 1 accessible)"
                401 -> false to "Invalid HF token (HTTP 401)"
                403 -> false to "Access denied (HTTP 403) — accept repo terms on Hugging Face"
                else -> false to "HF returned HTTP $code"
            }
        }.getOrElse { e ->
            false to "Check failed: ${e.message ?: "network error"}"
        }
    }

    fun isSafeDownloadUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        return uri.scheme?.lowercase() == "https" && !uri.host.isNullOrBlank()
    }

    /** Strict host check so a user's Hugging Face token is never sent to any other domain. */
    fun isHuggingFaceHost(rawUrl: String?): Boolean {
        if (!isSafeDownloadUrl(rawUrl)) return false
        val host = runCatching { URI(rawUrl!!.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "huggingface.co" || host.endsWith(".hf.co")
    }

    fun saveHfToken(context: Context, token: String) {
        val clean = token.trim()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_HF_TOKEN).apply()
        } else {
            prefs.edit().putString(KEY_HF_TOKEN, KeystoreCrypto.encryptOrPlain(clean)).apply()
        }
    }

    fun loadHfToken(context: Context): String? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_HF_TOKEN, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { KeystoreCrypto.decryptOrRaw(raw) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun clearHfToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_HF_TOKEN).apply()
    }

    fun maskedHfToken(context: Context): String? {
        val t = loadHfToken(context) ?: return null
        return if (t.length <= 6) "Saved (••••)" else "Saved (${t.take(3)}…••••)"
    }

    fun hasEnoughSpace(homeDir: File, approxSizeMb: Int): Boolean {
        val probe = if (homeDir.exists()) homeDir else homeDir.parentFile ?: return true
        val freeMb = probe.usableSpace / (1024L * 1024L)
        if (freeMb <= 0L) return true // unknown filesystem stats — don't falsely block
        return freeMb >= (approxSizeMb.coerceAtLeast(1) * 2L + 100L)
    }

    private fun update(id: String, state: ItemState) {
        _states.value = _states.value.toMutableMap().apply { put(id, state) }
    }

    fun gunzipToFile(gzFile: File, destFile: File): Long {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        var total = 0L
        try {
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
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun downloadOne(
        homeDir: File,
        spec: LocalModelRegistry.ModelSpec,
        bearerToken: String? = null
    ): Pair<Boolean, String> {
        val urlStr = spec.downloadUrl
        if (!isSafeDownloadUrl(urlStr)) {
            val msg = if (spec.isGated) "Gated license — manual install required" else "No direct public URL configured"
            update(spec.id, ItemState(Phase.FAILED, 0, msg))
            return false to msg
        }
        val cleanToken = bearerToken?.trim()?.takeIf { it.isNotEmpty() }
        if (spec.isGated && cleanToken == null) {
            val msg = "Save Hugging Face token above first"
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
        cancelledIds.remove(spec.id)
        var resumed = false
        var wasCancelled = false
        return runCatching {
            val existingBytes = if (dlTmp.isFile) dlTmp.length().coerceAtLeast(0L) else 0L
            update(spec.id, ItemState(Phase.DOWNLOADING, 0, if (existingBytes > 0L) "Resuming…" else "Connecting…", existingBytes, 0L))
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "AntiGemPro/3.0")
                if (cleanToken != null && isHuggingFaceHost(urlStr)) {
                    setRequestProperty("Authorization", "Bearer $cleanToken")
                }
                if (existingBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }
            val code = conn.responseCode
            // Server already has full file or range unsatisfied -> start fresh.
            if (code == 416 && existingBytes > 0L) {
                conn.disconnect()
                dlTmp.delete()
                return@runCatching downloadOne(homeDir, spec, bearerToken)
            }
            if (code !in 200..299) {
                conn.disconnect()
                val hint = if (code == 401 || code == 403) " (check HF token & accept repo license)" else ""
                error("HTTP $code$hint")
            }
            resumed = (code == 206 && existingBytes > 0L)
            val contentLen = conn.contentLengthLong.coerceAtLeast(0L)
            val totalLen = if (resumed && contentLen > 0L) existingBytes + contentLen else contentLen
            var readTotal = if (resumed) existingBytes else 0L
            var lastPct = -1
            dest.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                FileOutputStream(dlTmp, resumed).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (cancelledIds.remove(spec.id) || Thread.currentThread().isInterrupted) {
                            wasCancelled = true
                            error("Cancelled")
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (totalLen > 0L) {
                            val pct = ((readTotal * 100L) / totalLen).toInt().coerceIn(0, 99)
                            if (pct >= lastPct + 4) {
                                lastPct = pct
                                val msg = "${formatBytesMb(readTotal)} / ${formatBytesMb(totalLen)} ($pct%)"
                                update(spec.id, ItemState(Phase.DOWNLOADING, pct, msg, readTotal, totalLen))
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
            val mb = formatBytesMb(finalBytes)
            update(spec.id, ItemState(Phase.READY, 100, "Installed ($mb)", finalBytes, finalBytes))
            true to "Installed ${spec.label} ($mb)"
        }.getOrElse { e ->
            // Keep partial .download.tmp on cancel or transient IO errors so next tap resumes.
            val msg = e.message ?: "Download failed"
            val keepPartial = wasCancelled || (e is java.io.IOException && dlTmp.length() > 0L)
            if (!keepPartial) dlTmp.delete()
            update(
                spec.id,
                ItemState(
                    phase = if (wasCancelled) Phase.IDLE else Phase.FAILED,
                    percent = 0,
                    message = if (wasCancelled) "Cancelled (resumable)" else msg
                )
            )
            false to "${spec.label}: $msg"
        }
    }

    /** Downloads all verified public assets (plus gated HF models if [hfToken] is provided). */
    fun downloadAllVerified(homeDir: File, hfToken: String? = null): String {
        LocalModelRegistry.ensureDirectories(homeDir)
        val cleanToken = hfToken?.trim()?.takeIf { it.isNotEmpty() }
        val targets = LocalModelRegistry.SPECS.filter {
            isSafeDownloadUrl(it.downloadUrl) && (!it.isGated || cleanToken != null)
        }
        var okCount = 0
        var failCount = 0
        for (spec in targets) {
            val (ok, _) = downloadOne(homeDir, spec, bearerToken = if (spec.isGated) cleanToken else null)
            if (ok) okCount++ else failCount++
        }
        return "Setup complete: $okCount/${targets.size} downloaded" + if (failCount > 0) " ($failCount failed)" else ""
    }
}
