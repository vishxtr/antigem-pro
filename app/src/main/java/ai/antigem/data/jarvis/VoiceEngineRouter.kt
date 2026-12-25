package ai.antigem.data.jarvis

import java.io.File

/**
 * Self-healing 3-tier voice engine router ensuring zero broken states and zero required API keys:
 * - TIER_A_CLOUD_LIVE: Optional cloud Realtime/Live API (only when user explicitly configured a key).
 * - TIER_B_OFFLINE_ONNX: Optional local silero-vad + sherpa-onnx model pack in `~/.agents/voice-models/`.
 * - TIER_C_ANDROID_SILENT: Always-ready out-of-the-box default (silenced AndroidSpeechTranscriber + VoiceLexiconFixer).
 */
object VoiceEngineRouter {

    enum class Tier(val label: String) {
        TIER_A_CLOUD_LIVE("Tier A · Cloud Realtime"),
        TIER_B_OFFLINE_ONNX("Tier B · Offline Full-Duplex (VAD + ONNX)"),
        TIER_C_ANDROID_SILENT("Tier C · Silent Android Speech + Lexicon")
    }

    data class Status(
        val activeTier: Tier,
        val cloudKeyConfigured: Boolean,
        val offlinePackReady: Boolean,
        val modelsDir: String,
        val lexiconRuleCount: Int
    )

    fun modelsDir(homeDir: File): File = File(homeDir, ".agents/voice-models")

    fun isOfflinePackReady(homeDir: File): Boolean {
        val dir = modelsDir(homeDir)
        if (!dir.isDirectory) return false
        val hasVad = File(dir, "silero_vad.onnx").isFile
        val hasStt = dir.listFiles()?.any { it.isFile && it.extension == "onnx" && it.name != "silero_vad.onnx" } == true
        return hasVad && hasStt
    }

    fun selectTier(homeDir: File, cloudKeyConfigured: Boolean): Tier = when {
        cloudKeyConfigured -> Tier.TIER_A_CLOUD_LIVE
        isOfflinePackReady(homeDir) -> Tier.TIER_B_OFFLINE_ONNX
        else -> Tier.TIER_C_ANDROID_SILENT
    }

    fun status(homeDir: File, cloudKeyConfigured: Boolean = false): Status = Status(
        activeTier = selectTier(homeDir, cloudKeyConfigured),
        cloudKeyConfigured = cloudKeyConfigured,
        offlinePackReady = isOfflinePackReady(homeDir),
        modelsDir = modelsDir(homeDir).absolutePath,
        lexiconRuleCount = VoiceLexiconFixer.listRules().size
    )
}
