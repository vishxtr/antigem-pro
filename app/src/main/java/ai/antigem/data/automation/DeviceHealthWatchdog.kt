package ai.antigem.data.automation

import android.content.Context
import android.content.Intent
import android.os.StatFs
import android.provider.Settings

/**
 * Runtime health & preflight watchdog for Moto G54 5G:
 * - Storage preflight classification (`OK` / `LOW` < 2 GB / `CRITICAL` < 500 MB)
 * - Accessibility service status check + recovery deep-link intent
 * - Shizuku binder check via safe reflection (`pingBinder`) — never crashes if absent
 */
object DeviceHealthWatchdog {

    const val WARN_BYTES: Long = 2L * 1024L * 1024L * 1024L      // 2 GB
    const val CRITICAL_BYTES: Long = 500L * 1024L * 1024L        // 500 MB

    enum class StorageLevel { OK, LOW, CRITICAL, UNKNOWN }

    data class HealthReport(
        val freeBytes: Long,
        val storageLevel: StorageLevel,
        val accessibilityEnabled: Boolean,
        val shizukuAlive: Boolean
    ) {
        fun formatCompact(): String {
            val gb = if (freeBytes >= 0L) String.format("%.1f GB free", freeBytes / (1024.0 * 1024.0 * 1024.0)) else "unknown"
            val acc = if (accessibilityEnabled) "ON" else "OFF"
            val shz = if (shizukuAlive) "ALIVE" else "DOWN"
            return "Disk: $gb (${storageLevel.name}) · A11y: $acc · Shizuku: $shz"
        }
    }

    fun classifyStorage(freeBytes: Long): StorageLevel = when {
        freeBytes < 0L -> StorageLevel.UNKNOWN
        freeBytes < CRITICAL_BYTES -> StorageLevel.CRITICAL
        freeBytes < WARN_BYTES -> StorageLevel.LOW
        else -> StorageLevel.OK
    }

    fun isShizukuAlive(): Boolean = runCatching {
        val cls = Class.forName("rikka.shizuku.Shizuku")
        val method = cls.getMethod("pingBinder")
        (method.invoke(null) as? Boolean) == true
    }.getOrDefault(false)

    fun isAccessibilityEnabled(context: Context): Boolean = runCatching {
        val pkg = context.packageName
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        enabled.contains(pkg, ignoreCase = true)
    }.getOrDefault(false)

    fun inspect(context: Context): HealthReport {
        val freeBytes = runCatching {
            StatFs(context.filesDir.absolutePath).availableBytes
        }.getOrDefault(-1L)
        return HealthReport(
            freeBytes = freeBytes,
            storageLevel = classifyStorage(freeBytes),
            accessibilityEnabled = isAccessibilityEnabled(context),
            shizukuAlive = isShizukuAlive()
        )
    }

    /** Opens Android Accessibility settings so user can restore service in 1 tap. */
    fun openAccessibilitySettings(context: Context) {
        runCatching {
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
        }
    }
}
