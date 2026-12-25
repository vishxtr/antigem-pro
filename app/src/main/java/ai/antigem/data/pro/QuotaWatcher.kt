package ai.antigem.data.pro

import android.content.Context
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified quota-wall detector & fallback priority router across all 5 coding agents.
 * Tracks per-agent cooldowns so auto-switch never ping-pongs between two exhausted agents.
 */
object QuotaWatcher {
    private const val PREFS = "antipro_quota_watcher"
    private const val KEY_ORDER = "fallback_order"
    private const val KEY_AUTO = "auto_switch"
    private const val COOLDOWN_MS = 10 * 60 * 1000L

    val DEFAULT_ORDER = listOf(
        AgentKind.AGY,
        AgentKind.OPENCODE,
        AgentKind.CLAUDE,
        AgentKind.CODEX,
        AgentKind.DSH
    )

    private val _fallbackOrder = MutableStateFlow(DEFAULT_ORDER)
    val fallbackOrder: StateFlow<List<AgentKind>> = _fallbackOrder.asStateFlow()

    private val _autoSwitch = MutableStateFlow(false) // Safe default: Ask first via inline banner
    val autoSwitch: StateFlow<Boolean> = _autoSwitch.asStateFlow()

    private val exhaustedUntil = ConcurrentHashMap<AgentKind, Long>()

    private val quotaErrorPatterns = listOf(
        Regex("""\b429\b"""),
        Regex("""resource_exhausted""", RegexOption.IGNORE_CASE),
        Regex("""quota\s+(exceeded|reached|exhausted|limit)""", RegexOption.IGNORE_CASE),
        Regex("""rate\s*limit""", RegexOption.IGNORE_CASE),
        Regex("""too many requests""", RegexOption.IGNORE_CASE),
        Regex("""usage limit reached""", RegexOption.IGNORE_CASE)
    )

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ORDER, null)
        if (!raw.isNullOrBlank()) {
            val parsed = raw.split(',')
                .mapNotNull { name -> runCatching { AgentKind.valueOf(name.trim()) }.getOrNull() }
                .distinct()
            val full = parsed + DEFAULT_ORDER.filterNot { it in parsed }
            _fallbackOrder.value = full
        }
        _autoSwitch.value = prefs.getBoolean(KEY_AUTO, false)
    }

    fun setFallbackOrder(context: Context?, order: List<AgentKind>) {
        val normalized = (order.distinct() + DEFAULT_ORDER.filterNot { it in order })
        _fallbackOrder.value = normalized
        context?.applicationContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_ORDER, normalized.joinToString(",") { it.name })?.apply()
    }

    fun setAutoSwitch(context: Context?, enabled: Boolean) {
        _autoSwitch.value = enabled
        context?.applicationContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(KEY_AUTO, enabled)?.apply()
    }

    fun isQuotaError(text: String): Boolean {
        if (text.isBlank()) return false
        return quotaErrorPatterns.any { it.containsMatchIn(text) }
    }

    fun markExhausted(agent: AgentKind, nowMs: Long = System.currentTimeMillis(), cooldownMs: Long = COOLDOWN_MS) {
        exhaustedUntil[agent] = nowMs + cooldownMs
    }

    fun clearExhausted(agent: AgentKind) {
        exhaustedUntil.remove(agent)
    }

    fun isAvailable(agent: AgentKind, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = exhaustedUntil[agent] ?: return true
        if (nowMs >= until) {
            exhaustedUntil.remove(agent)
            return true
        }
        return false
    }

    fun remainingCooldownSeconds(agent: AgentKind, nowMs: Long = System.currentTimeMillis()): Long {
        val until = exhaustedUntil[agent] ?: return 0L
        return ((until - nowMs) / 1000L).coerceAtLeast(0L)
    }

    /** Picks the next healthy agent in the fallback order excluding [current]. */
    fun nextFallback(current: AgentKind, nowMs: Long = System.currentTimeMillis()): AgentKind? {
        val ordered = _fallbackOrder.value.filter { it != current }
        return ordered.firstOrNull { isAvailable(it, nowMs) }
    }

    fun clearForTests() {
        exhaustedUntil.clear()
        _fallbackOrder.value = DEFAULT_ORDER
        _autoSwitch.value = false
    }
}
