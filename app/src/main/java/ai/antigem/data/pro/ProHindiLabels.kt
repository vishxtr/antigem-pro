package ai.antigem.data.pro

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight bilingual (`EN / हिंदी`) label helper for AntiGem Pro UI panels.
 * Persists user preference in app-private SharedPreferences.
 */
object ProHindiLabels {
    private const val PREFS = "antipro_lang_prefs"
    private const val KEY_HINDI = "hindi_mode"

    private val _hindi = MutableStateFlow(false)
    val hindi: StateFlow<Boolean> = _hindi.asStateFlow()

    fun init(context: Context) {
        _hindi.value = runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_HINDI, false)
        }.getOrDefault(false)
    }

    fun setHindi(context: Context, enabled: Boolean) {
        _hindi.value = enabled
        val ignored = runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_HINDI, enabled).apply()
        }
        if (ignored.isFailure) return
    }

    fun t(en: String, hi: String): String = if (_hindi.value) hi else en

    enum class DockTab(val en: String, val hi: String) {
        HOME("Home", "होम"),
        CHAT("Chat", "चैट"),
        LIVE("Live", "लाइव"),
        WORK("Work", "काम"),
        MORE("More", "और");

        fun label(): String = if (_hindi.value) hi else en
    }

    fun quickDockTabs(): List<DockTab> = DockTab.entries

    // Full Pro Hub bilingual labels
    fun tabAgents(): String = t("Agents", "एजेंट")
    fun tabMemory(): String = t("Memory", "मेमोरी")
    fun tabSafety(): String = t("Safety", "सुरक्षा")
    fun proSuiteTitle(): String = t("Pro Suite (CRM · Briefing · Self-Improve)", "प्रो सूट (CRM · ब्रीफिंग · सुधार)")
    fun dailyBriefing(): String = t("Daily Briefing", "दैनिक ब्रीफिंग")
    fun approveImprove(): String = t("Approve L0/L1", "मंजूरी दें")
    fun backupNow(): String = t("Backup Now", "बैकअप लें")
    fun restoreSetup(): String = t("Restore Setup", "रीस्टोर करें")
    fun stopAll(): String = t("STOP ALL", "सब रोकें")
}
