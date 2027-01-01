package ai.antigem.data.automation

import java.util.Locale

/**
 * Pure-Kotlin local notification auto-triage classifier (EN + Hinglish + Hindi).
 * Classifies incoming notifications so Jarvis surfaces urgent/important alerts first
 * and deprioritizes promotional spam — 100% on-device, zero network calls.
 */
object NotificationAutoTriage {

    enum class Priority(val rank: Int, val label: String) {
        URGENT(3, "urgent"),
        IMPORTANT(2, "important"),
        NORMAL(1, "normal"),
        LOW_PROMO(0, "promo")
    }

    private val PROMO_TERMS = listOf(
        "sale", "discount", "offer", "cashback", "coupon", "flat %", "deal of",
        "limited time", "shop now", "unsubscribe", "flash sale", "off on", "promo",
        "free delivery", "bumper", "mega deal", "clearance", "धमाका", "ऑफर", "छूट"
    )

    private val URGENT_TERMS = listOf(
        "missed call", "emergency", "sos", "urgent", "security alert", "login attempt",
        "suspicious", "otp", "one-time password", "verification code", "arriving now",
        "out for delivery", "at your door", "call me", "asap", "तुरंत", "जरूरी"
    )

    private val IMPORTANT_PACKAGES = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "com.google.android.apps.messaging",
        "com.android.mms", "com.google.android.gm", "com.android.dialer", "com.google.android.dialer",
        "com.google.android.calendar", "com.android.deskclock", "com.google.android.deskclock"
    )

    private val IMPORTANT_TERMS = listOf(
        "delivered", "shipped", "order confirmed", "flight", "train", "pnr", "meeting",
        "reminder", "invoice", "payment", "credited", "debited", "failed", "deadline",
        "रिमाइंडर", "डिलीवरी", "मीटिंग"
    )

    fun classify(packageName: String, title: String, text: String): Priority {
        val pkg = packageName.trim().lowercase(Locale.US)
        val hay = "$title $text".lowercase(Locale.US)
        if (URGENT_TERMS.any { hay.contains(it) }) return Priority.URGENT
        if (PROMO_TERMS.any { hay.contains(it) }) return Priority.LOW_PROMO
        if (pkg in IMPORTANT_PACKAGES || IMPORTANT_TERMS.any { hay.contains(it) }) return Priority.IMPORTANT
        return Priority.NORMAL
    }
}
