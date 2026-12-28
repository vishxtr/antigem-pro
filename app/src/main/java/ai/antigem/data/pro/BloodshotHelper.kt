package ai.antigem.data.pro

import java.io.File
import java.util.Locale

/**
 * Helper for **Bloodshot** (`anomalyco/bloodshot` v0.1.1, MIT) — a code-first 3D/2D film studio
 * written in Blood.
 *
 * Honest platform note: as of `v0.1.1`, upstream publishes prebuilt binaries only for
 * `linux-x64` and `macos-arm64` (no `linux-arm64` / Android prebuilt yet), and path-traced
 * rendering is heavy even on desktop laptops. This helper lets mobile agents draft `.blood`
 * scenes, validate safe `--set` parameter sweeps, and hand off renders cleanly to a paired
 * PC/Linux x64 host (or run locally if a user builds/installs an `arm64` binary later).
 */
object BloodshotHelper {

    const val VERSION = "v0.1.1"
    const val INSTALL_SCRIPT_URL =
        "https://github.com/anomalyco/bloodshot/releases/download/v0.1.1/install.sh"
    const val LINUX_X64_INSTALL_CMD =
        "curl -fsSL https://github.com/anomalyco/bloodshot/releases/download/v0.1.1/install.sh | sh"

    private val SAFE_KEY = Regex("""^[a-zA-Z_][a-zA-Z0-9_]{0,40}$""")
    private val SAFE_VAL = Regex("""^[a-zA-Z0-9._-]{1,48}$""")

    fun defaultBinaryFile(homeDir: File): File = File(homeDir, ".agents/models/bin/bloodshot")

    fun isBinaryInstalled(homeDir: File): Boolean {
        val bin = defaultBinaryFile(homeDir)
        return bin.isFile && bin.length() >= 1_000_000L
    }

    fun statusLine(homeDir: File): String =
        if (isBinaryInstalled(homeDir)) {
            "Bloodshot: ready (local bin)"
        } else {
            "Bloodshot $VERSION: PC/x64 recommended (no linux-arm64 prebuilt)"
        }

    /** Validates and encodes `--set key=value` overrides safely (no shell metacharacters). */
    fun encodeSetFlags(params: Map<String, String>): List<String> {
        val out = ArrayList<String>()
        for ((k, v) in params) {
            val key = k.trim()
            val value = v.trim()
            if (SAFE_KEY.matches(key) && SAFE_VAL.matches(value)) {
                out.add("--set")
                out.add("$key=$value")
            }
        }
        return out
    }

    fun buildStillArgs(
        binaryPath: String,
        atSeconds: Double,
        params: Map<String, String> = emptyMap()
    ): List<String> {
        val safeAt = if (atSeconds.isFinite()) atSeconds.coerceIn(0.0, 3_600.0) else 0.0
        return buildList {
            add(binaryPath)
            add("--still")
            add("--at")
            add(String.format(Locale.US, "%.2f", safeAt))
            addAll(encodeSetFlags(params))
        }
    }

    fun buildRenderArgs(
        binaryPath: String,
        params: Map<String, String> = emptyMap()
    ): List<String> = buildList {
        add(binaryPath)
        add("render")
        addAll(encodeSetFlags(params))
    }

    fun buildQaArgs(binaryPath: String): List<String> = listOf(binaryPath, "qa")

    /** Generates a clean, beat-synced starter `.blood` draft agents can inspect & send to PC/x64. */
    fun starterBeatTitleTemplate(title: String = "AntiGem Pro", bpm: Double = 120.0): String {
        val safeTitle = title.replace("\"", "").replace('\n', ' ').replace('\r', ' ').trim().ifEmpty { "AntiGem Pro" }.take(40)
        val safeBpm = if (bpm.isFinite()) bpm.coerceIn(40.0, 240.0) else 120.0
        return """
            // Draft for Bloodshot $VERSION (render on paired Linux x64 / macOS arm64 host)
            // Suggested run: bloodshot render   |   Pre-flight: bloodshot qa
            const TITLE = "$safeTitle";
            const BPM = ${String.format(Locale.US, "%.1f", safeBpm)};
            const GRID = bloodshot.BeatGrid.new(BPM);
            // Params overridable via --set duration=2.5 --set exposure=1.0
        """.trimIndent()
    }
}
