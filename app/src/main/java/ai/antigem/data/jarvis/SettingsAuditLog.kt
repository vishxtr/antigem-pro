package ai.antigem.data.jarvis

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bounded persistent audit log (last 50 entries) for autonomous settings changes made via
 * jarvis_set_setting and jarvis_set_settings_batch, enabling history inspection and one-tap rollback.
 */
object SettingsAuditLog {
    private const val PREFS = "antipro_settings_audit"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 50

    data class Entry(
        val ts: Long,
        val key: String,
        val oldValue: String?,
        val newValue: String?,
        val source: String
    )

    @Synchronized
    fun record(context: Context, key: String, oldValue: String?, newValue: String?, source: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_ENTRIES, "[]")) }.getOrElse { JSONArray() }
        val entry = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("key", key)
            .put("old", oldValue ?: JSONObject.NULL)
            .put("new", newValue ?: JSONObject.NULL)
            .put("source", source)
        val next = JSONArray()
        val start = (arr.length() + 1 - MAX_ENTRIES).coerceAtLeast(0)
        for (i in start until arr.length()) {
            next.put(arr.getJSONObject(i))
        }
        next.put(entry)
        prefs.edit().putString(KEY_ENTRIES, next.toString()).apply()
    }

    @Synchronized
    fun list(context: Context, limit: Int = 20): List<Entry> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_ENTRIES, "[]")) }.getOrElse { return emptyList() }
        val out = ArrayList<Entry>()
        val count = limit.coerceIn(1, MAX_ENTRIES)
        for (i in (arr.length() - 1) downTo (arr.length() - count).coerceAtLeast(0)) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Entry(
                    ts = o.optLong("ts"),
                    key = o.optString("key"),
                    oldValue = if (o.isNull("old")) null else o.optString("old"),
                    newValue = if (o.isNull("new")) null else o.optString("new"),
                    source = o.optString("source")
                )
            )
        }
        return out
    }

    @Synchronized
    fun popLast(context: Context, count: Int = 1): List<Entry> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_ENTRIES, "[]")) }.getOrElse { return emptyList() }
        if (arr.length() == 0) return emptyList()
        val n = count.coerceIn(1, arr.length())
        val popped = ArrayList<Entry>(n)
        for (i in (arr.length() - 1) downTo (arr.length() - n)) {
            val o = arr.optJSONObject(i) ?: continue
            popped.add(
                Entry(
                    ts = o.optLong("ts"),
                    key = o.optString("key"),
                    oldValue = if (o.isNull("old")) null else o.optString("old"),
                    newValue = if (o.isNull("new")) null else o.optString("new"),
                    source = o.optString("source")
                )
            )
        }
        val remaining = JSONArray()
        for (i in 0 until (arr.length() - n)) {
            remaining.put(arr.getJSONObject(i))
        }
        prefs.edit().putString(KEY_ENTRIES, remaining.toString()).apply()
        return popped
    }
}
