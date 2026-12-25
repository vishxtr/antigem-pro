package ai.antigem.data.automation

import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Direct zero-UI-tree Android Intent shortcuts so agents jump straight to system actions/pages
 * without reading accessibility trees or burning screenshot tokens.
 */
object AndroidIntentShortcuts {

    val supported = listOf(
        "wifi", "bluetooth", "dnd", "battery", "display",
        "sound", "storage", "apps", "accessibility", "developer", "date", "airplane"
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
        else -> null
    }

    fun launch(context: Context, name: String): Result<String> = runCatching {
        val action = resolveAction(name)
            ?: throw IllegalArgumentException("Unknown shortcut '$name'. Supported: ${supported.joinToString()}")
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        "Opened shortcut '$name' directly (0 UI-tree tokens)."
    }
}
