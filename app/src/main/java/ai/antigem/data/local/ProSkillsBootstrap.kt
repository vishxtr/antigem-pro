package ai.antigem.data.local

import android.content.Context
import ai.antigem.BuildConfig
import ai.antigem.data.jarvis.JarvisMcp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Extracts bundled AntiGem Pro skills from `assets/pro_skills/` into `~/.agents/skills/`
 * on first launch or after an app upgrade, then syncs them to all 5 coding agent skill dirs
 * (`claude`, `codex`, `agy`, `opencode`, `dsh`). Runs completely off the main thread.
 */
object ProSkillsBootstrap {
    private const val PREFS = "antipro_skills_bootstrap"
    private const val KEY_VERSION = "extracted_version_code"
    private const val ASSET_ROOT = "pro_skills"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun ensureExtractedAsync(context: Context) {
        val app = context.applicationContext
        scope.launch {
            runCatching { extractIfNeeded(app) }
        }
    }

    private suspend fun extractIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val home = LocalEnvironmentManager.getHomeDir(context)
        val sharedRoot = File(home, ".agents/skills")
        val lastVersion = prefs.getInt(KEY_VERSION, -1)
        val assetSkills = context.assets.list(ASSET_ROOT)?.filter { it.isNotBlank() }.orEmpty()
        if (assetSkills.isEmpty()) return

        val missingAny = assetSkills.any { !File(sharedRoot, "$it/SKILL.md").isFile }
        if (lastVersion == BuildConfig.VERSION_CODE && !missingAny) return

        sharedRoot.mkdirs()
        var extracted = 0
        for (skillName in assetSkills) {
            val targetDir = File(sharedRoot, skillName)
            val files = context.assets.list("$ASSET_ROOT/$skillName").orEmpty()
            if (files.isEmpty()) continue
            targetDir.mkdirs()
            for (fileName in files) {
                val outFile = File(targetDir, fileName)
                if (outFile.exists() && lastVersion == BuildConfig.VERSION_CODE) continue
                context.assets.open("$ASSET_ROOT/$skillName/$fileName").use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
            extracted++
        }

        if (extracted > 0) {
            JarvisMcp.syncSharedSkillsFromUi(context)
        }
        prefs.edit().putInt(KEY_VERSION, BuildConfig.VERSION_CODE).apply()
    }
}
