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
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_HINDI, enabled).apply()
        }
    }

    fun t(en: String, hi: String): String = if (_hindi.value) hi else en
}
