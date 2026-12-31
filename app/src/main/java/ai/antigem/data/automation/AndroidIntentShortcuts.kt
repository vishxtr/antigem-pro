package ai.antigem.data.automation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Tier 1: Direct zero-UI-tree Android Intent shortcuts, app launcher, and safe deep-link router.
 * Jumps straight to apps, account/sync panels, and system actions in ~20-80 ms with 0 screenshot tokens.
 */
object AndroidIntentShortcuts {

    val supported = listOf(
        "wifi", "bluetooth", "dnd", "battery", "display",
        "sound", "storage", "apps", "accessibility", "developer", "date", "airplane",
        "notifications", "accounts", "sync", "privacy", "security", "location",
        "nfc", "hotspot", "data_usage", "vpn", "default_apps", "cast", "home"
    )

    val allowedDeepLinkSchemes = setOf(
        "https", "http", "tel", "mailto", "geo", "sms", "smsto", "upi", "whatsapp", "market"
    )

    fun resolveAction(name: String): String? = when (name.trim().lowercase()) {
        "wifi" -> Settings.ACTION_WIFI_SETTINGS
        "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
        "dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
        "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
        "display" -> Settings.ACTION_DISPLAY_SETTINGS
        "sound" -> Settings.ACTION_SOUND_SETTINGS
        "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
        "apps" -> Settings.ACTION_APPLICATION_SETTINGS
        "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
        "developer", "dev_options" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
        "date" -> Settings.ACTION_DATE_SETTINGS
        "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
        "notifications", "notification_settings" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
        "notification_access", "notification_listener" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
        "accounts", "account" -> Settings.ACTION_ADD_ACCOUNT
        "sync" -> Settings.ACTION_SYNC_SETTINGS
        "privacy" -> Settings.ACTION_PRIVACY_SETTINGS
        "security" -> Settings.ACTION_SECURITY_SETTINGS
        "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
        "nfc" -> Settings.ACTION_NFC_SETTINGS
        "hotspot", "tethering" -> "android.settings.TETHER_SETTINGS"
        "data_usage", "data", "mobile_data" -> Settings.ACTION_DATA_USAGE_SETTINGS
        "vpn" -> Settings.ACTION_VPN_SETTINGS
        "default_apps" -> Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS
        "cast", "wireless_display" -> Settings.ACTION_CAST_SETTINGS
        "home" -> Intent.ACTION_MAIN
        else -> null
    }

    fun isAllowedDeepLinkScheme(uriString: String): Boolean {
        val raw = uriString.trim()
        val colon = raw.indexOf(':')
        if (colon <= 0) return false
        val scheme = raw.substring(0, colon).lowercase()
        return scheme in allowedDeepLinkSchemes
    }

    /**
     * Pure-Kotlin fuzzy app matcher: exact label -> exact package -> label prefix ->
     * label substring -> package substring. Returns `(label, packageName)` or null.
     */
    fun resolveAppPackageName(query: String, installed: List<Pair<String, String>>): Pair<String, String>? {
        val q = query.trim().lowercase()
        if (q.isEmpty() || installed.isEmpty()) return null
        installed.firstOrNull { it.first.equals(q, ignoreCase = true) }?.let { return it }
        installed.firstOrNull { it.second.equals(q, ignoreCase = true) }?.let { return it }
        installed.firstOrNull { it.first.lowercase().startsWith(q) }?.let { return it }
        installed.firstOrNull { it.first.lowercase().contains(q) }?.let { return it }
        installed.firstOrNull { it.second.lowercase().contains(q) }?.let { return it }
        return null
    }

    fun listLaunchableApps(context: Context): List<Pair<String, String>> = runCatching {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(intent, 0)
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: pkg
                label to pkg
            }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }.getOrDefault(emptyList())

    fun launch(context: Context, name: String): Result<String> = runCatching {
        val key = name.trim().lowercase()
        val action = resolveAction(key)
            ?: throw IllegalArgumentException("Unknown shortcut '$name'. Supported: ${supported.joinToString()}")
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply {
            if (key == "home") addCategory(Intent.CATEGORY_HOME)
            if (key == "notifications" || key == "notification_settings") {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        }
        context.startActivity(intent)
        "Opened shortcut '$name' directly (0 UI-tree tokens)."
    }

    fun openApp(context: Context, query: String): Result<String> = runCatching {
        val apps = listLaunchableApps(context)
        val match = resolveAppPackageName(query, apps)
            ?: throw IllegalArgumentException("No launchable app found matching '$query'.")
        val launchIntent = context.packageManager.getLaunchIntentForPackage(match.second)
            ?: throw IllegalStateException("App '${match.first}' (${match.second}) has no launcher activity.")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        "Opened ${match.first} (${match.second})."
    }

    fun openDeepLink(context: Context, uriString: String): Result<String> = runCatching {
        val raw = uriString.trim()
        if (!isAllowedDeepLinkScheme(raw)) {
            throw IllegalArgumentException("Blocked or unsupported URI scheme in '$raw'.")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(raw)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        "Opened deep link '$raw'."
    }
}
