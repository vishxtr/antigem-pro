package ai.antigem.data.pro

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tracks one-time explicit user approvals for security/policy settings requested by AI agents.
 * Supports scopes: "session" (in-memory only), "24h" (persisted), or "always" (until revoked).
 */
object SettingsApprovalStore {
    private const val PREFS = "antipro_security_approvals"
    private const val KEY_GRANTS = "grants"

    data class Grant(
        val key: String,
        val value: String,
        val scope: String, // "session", "24h", "always"
        val grantedAt: Long,
        val expiresAt: Long?, // null for always
        val reason: String
    )

    private val lock = Any()
    private val grantsMap = LinkedHashMap<String, Grant>()
    private val _grants = MutableStateFlow<List<Grant>>(emptyList())
    val grants: StateFlow<List<Grant>> = _grants.asStateFlow()

    fun init(context: Context) = synchronized(lock) {
        grantsMap.clear()
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_GRANTS, "[]")) }.getOrElse { JSONArray() }
        val now = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val exp = if (o.isNull("expires_at")) null else o.optLong("expires_at")
            if (exp != null && now >= exp) continue
            val g = Grant(
                key = o.optString("key"),
                value = o.optString("value"),
                scope = o.optString("scope", "24h"),
                grantedAt = o.optLong("granted_at"),
                expiresAt = exp,
                reason = o.optString("reason")
            )
            if (g.key.isNotBlank()) grantsMap[g.key] = g
        }
        _grants.value = grantsMap.values.toList()
    }

    fun recordGrant(context: Context, key: String, value: String, scope: String = "24h", reason: String = "") = synchronized(lock) {
        val now = System.currentTimeMillis()
        val cleanScope = when (scope.lowercase()) {
            "session" -> "session"
            "always" -> "always"
            else -> "24h"
        }
        val expires = when (cleanScope) {
            "24h" -> now + 24L * 60L * 60L * 1000L
            "session" -> now + 4L * 60L * 60L * 1000L
            else -> null
        }
        grantsMap[key] = Grant(key, value, cleanScope, now, expires, reason.take(200))
        persistLocked(context)
    }

    fun hasActiveGrant(key: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val g = grantsMap[key] ?: return false
        if (g.expiresAt != null && nowMs >= g.expiresAt) {
            grantsMap.remove(key)
            _grants.value = grantsMap.values.toList()
            return false
        }
        return true
    }

    fun revoke(context: Context, key: String) = synchronized(lock) {
        if (grantsMap.remove(key) != null) persistLocked(context)
    }

    fun revokeAll(context: Context) = synchronized(lock) {
        grantsMap.clear()
        persistLocked(context)
    }

    private fun persistLocked(context: Context) {
        _grants.value = grantsMap.values.toList()
        val arr = JSONArray()
        grantsMap.values.filter { it.scope != "session" }.forEach { g ->
            arr.put(
                JSONObject()
                    .put("key", g.key)
                    .put("value", g.value)
                    .put("scope", g.scope)
                    .put("granted_at", g.grantedAt)
                    .put("expires_at", g.expiresAt ?: JSONObject.NULL)
                    .put("reason", g.reason)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_GRANTS, arr.toString()).apply()
    }
}
