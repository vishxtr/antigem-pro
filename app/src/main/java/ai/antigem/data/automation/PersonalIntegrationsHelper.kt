package ai.antigem.data.automation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/**
 * Zero-root, per-capability scoped personal integrations:
 * - Calendar (`READ_CALENDAR` -> upcoming events)
 * - Contacts (`READ_CONTACTS` -> name/phone lookup)
 * - SAF (persisted external folder/file URI permissions)
 *
 * Returns empty lists cleanly when permission is not granted (never crashes).
 */
object PersonalIntegrationsHelper {

    data class CalendarEvent(val title: String, val startMs: Long, val endMs: Long)
    data class ContactHit(val name: String, val phone: String)

    fun hasCalendarPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun hasContactsPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun upcomingEvents(context: Context, maxCount: Int = 10, windowHours: Long = 72L): List<CalendarEvent> {
        if (!hasCalendarPermission(context)) return emptyList()
        val now = System.currentTimeMillis()
        val end = now + windowHours * 3_600_000L
        val out = ArrayList<CalendarEvent>()
        val projection = arrayOf(
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND
        )
        try {
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection,
                "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?",
                arrayOf(now.toString(), end.toString()),
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < maxCount.coerceIn(1, 50)) {
                    out.add(CalendarEvent(c.getString(0).orEmpty(), c.getLong(1), c.getLong(2)))
                }
            }
        } catch (_: Throwable) {
            // Permission revoked or provider unavailable
        }
        return out
    }

    fun findContacts(context: Context, query: String, maxCount: Int = 10): List<ContactHit> {
        if (!hasContactsPermission(context) || query.isBlank()) return emptyList()
        val q = "%${query.trim()}%"
        val out = ArrayList<ContactHit>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf(q),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < maxCount.coerceIn(1, 50)) {
                    out.add(ContactHit(c.getString(0).orEmpty(), c.getString(1).orEmpty()))
                }
            }
        } catch (_: Throwable) {
            // Permission revoked or provider unavailable
        }
        return out
    }

    fun persistedSafUris(context: Context): List<String> = runCatching {
        context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
    }.getOrDefault(emptyList())
}
