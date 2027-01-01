package ai.antigem.data.automation

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import ai.antigem.data.pro.AntiproRustCore
import java.util.ArrayDeque

/**
 * Local-first NotificationListenerService so Jarvis can read, summarize, dismiss, and
 * direct-reply to notifications (WhatsApp/SMS/email/etc.) without opening each app or
 * taking screenshots.
 *
 * Security: OTPs, PINs, cards, and banking notifications are scrubbed/blocked locally via
 * [SensitivePackageGuard] + [AntiproRustCore.redactSensitiveOrNull] BEFORE storage.
 */
class PhoneAgentNotifications : NotificationListenerService() {

    data class Entry(
        val key: String,
        val packageName: String,
        val title: String,
        val text: String,
        val postedAtMs: Long,
        val canReply: Boolean,
        val priority: NotificationAutoTriage.Priority = NotificationAutoTriage.Priority.NORMAL
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        val notif = sbn.notification ?: return
        if ((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val extras = notif.extras ?: Bundle.EMPTY
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val rawText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (rawTitle.isBlank() && rawText.isBlank()) return

        val replyAction = findReplyAction(notif)
        synchronized(lock) {
            if (replyAction != null) {
                replyActions[sbn.key] = replyAction
            } else {
                replyActions.remove(sbn.key)
            }
            recordInternal(
                key = sbn.key,
                packageName = pkg,
                rawTitle = rawTitle,
                rawText = rawText,
                postedAtMs = sbn.postTime,
                canReply = replyAction != null
            )
        }
        instance = this
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        synchronized(lock) {
            replyActions.remove(sbn.key)
        }
    }

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    private fun findReplyAction(notification: Notification): Notification.Action? {
        val actions = notification.actions ?: return null
        return actions.firstOrNull { action ->
            val inputs = action.remoteInputs
            inputs != null && inputs.isNotEmpty()
        }
    }

    companion object {
        private const val MAX_ENTRIES = 40
        private val lock = Any()
        private val ring = ArrayDeque<Entry>(MAX_ENTRIES)
        private val replyActions = HashMap<String, Notification.Action>()

        @Volatile private var instance: PhoneAgentNotifications? = null

        /** Scrubs sensitive info locally and inserts into the bounded ring buffer. */
        fun recordInternal(
            key: String,
            packageName: String,
            rawTitle: String,
            rawText: String,
            postedAtMs: Long,
            canReply: Boolean
        ): Entry? {
            val combined = "$rawTitle $rawText"
            if (SensitivePackageGuard.shouldBlockScreenOrNotification(packageName, combined)) {
                val redactedEntry = Entry(
                    key = key,
                    packageName = packageName,
                    title = "[Protected notification]",
                    text = "[Redacted locally: sensitive/OTP content]",
                    postedAtMs = postedAtMs,
                    canReply = false
                )
                pushEntry(redactedEntry)
                return redactedEntry
            }
            val safeTitle = scrub(rawTitle).take(120)
            val safeText = scrub(rawText).take(400)
            val priority = NotificationAutoTriage.classify(packageName, rawTitle, rawText)
            val entry = Entry(key, packageName, safeTitle, safeText, postedAtMs, canReply, priority)
            pushEntry(entry)
            return entry
        }

        private fun pushEntry(entry: Entry) {
            synchronized(lock) {
                ring.removeAll { it.key == entry.key }
                ring.addFirst(entry)
                while (ring.size > MAX_ENTRIES) ring.removeLast()
            }
        }

        private fun scrub(raw: String): String {
            if (raw.isEmpty()) return ""
            val redacted = SensitiveScreenRedactor.redactText(raw)
            return ai.antigem.data.pro.TaintFirewall.inspectUntrustedText(
                redacted,
                ai.antigem.data.pro.TaintFirewall.TrustLevel.UNTRUSTED_NOTIFICATION
            ).sanitized
        }

        fun recent(limit: Int = 15, packageFilter: String = ""): List<Entry> {
            val cap = limit.coerceIn(1, MAX_ENTRIES)
            val filter = packageFilter.trim().lowercase()
            synchronized(lock) {
                return ring.asSequence()
                    .filter { filter.isEmpty() || it.packageName.lowercase().contains(filter) }
                    .take(cap)
                    .toList()
            }
        }

        fun isConnected(): Boolean = instance != null

        fun isAccessEnabled(context: Context): Boolean = runCatching {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            val expected = ComponentName(context, PhoneAgentNotifications::class.java).flattenToString()
            flat.contains(expected) || flat.contains(PhoneAgentNotifications::class.java.name)
        }.getOrDefault(false)

        fun dismiss(key: String): Result<String> = runCatching {
            val svc = instance ?: throw IllegalStateException("Notification listener not connected.")
            svc.cancelNotification(key)
            synchronized(lock) {
                ring.removeAll { it.key == key }
                replyActions.remove(key)
            }
            "Dismissed notification."
        }

        fun reply(context: Context, key: String, message: String): Result<String> = runCatching {
            val text = message.trim()
            if (text.isEmpty()) throw IllegalArgumentException("Reply message cannot be empty.")
            val action = synchronized(lock) { replyActions[key] }
                ?: throw IllegalStateException("Notification does not support direct reply or has expired.")
            val inputs = action.remoteInputs ?: throw IllegalStateException("Missing RemoteInput.")
            val fillIn = Intent()
            val bundle = Bundle()
            for (ri in inputs) {
                bundle.putCharSequence(ri.resultKey, text)
            }
            RemoteInput.addResultsToIntent(inputs, fillIn, bundle)
            action.actionIntent.send(context, 0, fillIn)
            "Replied to notification."
        }

        fun clearForTests() {
            synchronized(lock) {
                ring.clear()
                replyActions.clear()
            }
        }
    }
}
