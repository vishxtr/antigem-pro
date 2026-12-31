package ai.antigem.data.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import ai.antigem.data.adb.ShizukuShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Tier 0: On-device fast-path command router (~10-80 ms, 0 LLM calls, 0 screenshots).
 *
 * Matches crisp, single-intent English + Hinglish commands BEFORE calling the LLM.
 * Multi-clause commands ("open youtube and search...") intentionally return `null`
 * so the full agentic LLM handles multi-step planning.
 */
object PhoneFastPathRouter {

    sealed class Action {
        data class OpenApp(val query: String) : Action()
        data class CloseApp(val query: String) : Action()
        data class OpenShortcut(val key: String) : Action()
        data class Dial(val number: String) : Action()
        data class DeepLink(val uri: String) : Action()
        data class GlobalNav(val kind: String) : Action() // home, back, recents, notifications
        data class Volume(val mode: String) : Action() // up, down, mute, unmute
        data class Flashlight(val on: Boolean) : Action()
        data object ReadNotifications : Action()
        data class RunMacro(val name: String) : Action()
    }

    private val MULTI_CLAUSE_MARKERS = listOf(
        " and ", " then ", " after ", " aur ", " phir ", " fir ", " uske baad ", ","
    )

    private val OPEN_PREFIXES = listOf("open ", "launch ", "start ")
    private val CLOSE_PREFIXES = listOf("close ", "kill ", "force stop ", "stop app ")

    private val SHORTCUT_ALIASES = mapOf(
        "wifi" to "wifi", "wi-fi" to "wifi", "wifi settings" to "wifi",
        "bluetooth" to "bluetooth", "bluetooth settings" to "bluetooth",
        "dnd" to "dnd", "do not disturb" to "dnd",
        "battery" to "battery", "battery settings" to "battery",
        "display" to "display", "display settings" to "display",
        "sound" to "sound", "sound settings" to "sound",
        "storage" to "storage", "storage settings" to "storage",
        "apps" to "apps", "app settings" to "apps",
        "accessibility" to "accessibility", "accessibility settings" to "accessibility",
        "developer options" to "developer", "dev options" to "developer",
        "airplane mode" to "airplane", "flight mode" to "airplane",
        "accounts" to "accounts", "account settings" to "accounts", "accounts settings" to "accounts", "add account" to "accounts",
        "sync" to "sync", "sync settings" to "sync",
        "privacy" to "privacy", "privacy settings" to "privacy",
        "security" to "security", "security settings" to "security",
        "location" to "location", "gps" to "location",
        "nfc" to "nfc", "hotspot" to "hotspot", "tethering" to "hotspot",
        "mobile data" to "data_usage", "data usage" to "data_usage",
        "vpn" to "vpn", "default apps" to "default_apps", "cast" to "cast",
        "notification access" to "notification_access", "notification settings" to "notifications"
    )

    /** Pure-Kotlin parser — returns `null` for complex/multi-step requests so the LLM handles them. */
    fun parse(rawInput: String): Action? {
        val text = rawInput.trim().trimEnd('.', '!', '?')
        if (text.isEmpty() || text.length > 80) return null
        val lower = text.lowercase()

        // Never swallow multi-step sentences ("open youtube and search ...").
        if (MULTI_CLAUSE_MARKERS.any { lower.contains(it) }) return null

        // Global navigation
        when (lower) {
            "home", "go home", "home screen" -> return Action.GlobalNav("home")
            "back", "go back", "peeche jao", "piche jao" -> return Action.GlobalNav("back")
            "recents", "recent apps", "open recents" -> return Action.GlobalNav("recents")
            "open notifications", "show notifications", "notification shade" -> return Action.GlobalNav("notifications")
            "read notifications", "check notifications", "my notifications", "any notifications" ->
                return Action.ReadNotifications
            "volume up", "louder", "increase volume", "awaz badhao" -> return Action.Volume("up")
            "volume down", "quieter", "decrease volume", "awaz kam karo" -> return Action.Volume("down")
            "mute", "mute volume", "silent" -> return Action.Volume("mute")
            "unmute", "unmute volume" -> return Action.Volume("unmute")
            "torch on", "flashlight on", "turn on torch", "turn on flashlight", "torch chalu karo", "torch jalao" ->
                return Action.Flashlight(true)
            "torch off", "flashlight off", "turn off torch", "turn off flashlight", "torch band karo" ->
                return Action.Flashlight(false)
        }

        // Exact shortcut match or "open <shortcut>"
        SHORTCUT_ALIASES[lower]?.let { return Action.OpenShortcut(it) }
        for (prefix in OPEN_PREFIXES) {
            if (lower.startsWith(prefix)) {
                val target = text.substring(prefix.length).trim()
                val targetLower = target.lowercase()
                SHORTCUT_ALIASES[targetLower]?.let { return Action.OpenShortcut(it) }
                if (targetLower.startsWith("http://") || targetLower.startsWith("https://")) {
                    return Action.DeepLink(target)
                }
                if (target.isNotEmpty() && target.split(' ').size <= 3) {
                    return Action.OpenApp(target)
                }
            }
        }

        // Hinglish suffix: "<app> kholo"
        if (lower.endsWith(" kholo")) {
            val target = text.substring(0, text.length - 6).trim()
            val targetLower = target.lowercase()
            SHORTCUT_ALIASES[targetLower]?.let { return Action.OpenShortcut(it) }
            if (target.isNotEmpty() && target.split(' ').size <= 3) {
                return Action.OpenApp(target)
            }
        }

        // Close / force-stop app
        for (prefix in CLOSE_PREFIXES) {
            if (lower.startsWith(prefix)) {
                val target = text.substring(prefix.length).trim()
                if (target.isNotEmpty() && target.split(' ').size <= 3) {
                    return Action.CloseApp(target)
                }
            }
        }
        if (lower.endsWith(" band karo")) {
            val target = text.substring(0, text.length - 10).trim()
            if (target.isNotEmpty() && target.split(' ').size <= 3) {
                return Action.CloseApp(target)
            }
        }

        // Direct dial (numeric/plus only so "call Mom" still routes to LLM contact lookup)
        if (lower.startsWith("call ") || lower.startsWith("dial ")) {
            val arg = text.substring(5).trim()
            val cleaned = arg.replace(" ", "").replace("-", "")
            if (cleaned.length >= 3 && cleaned.all { it.isDigit() || it == '+' || it == '*' || it == '#' }) {
                return Action.Dial(cleaned)
            }
        }

        // Macro replay
        if (lower.startsWith("run macro ")) {
            val name = text.substring(10).trim()
            if (name.isNotEmpty()) return Action.RunMacro(name)
        }

        return null
    }

    /** Executes a parsed fast-path [Action] directly on-device. */
    suspend fun execute(context: Context, action: Action): Result<String> = when (action) {
        is Action.OpenShortcut -> AndroidIntentShortcuts.launch(context, action.key)
        is Action.OpenApp -> AndroidIntentShortcuts.openApp(context, action.query)
        is Action.DeepLink -> AndroidIntentShortcuts.openDeepLink(context, action.uri)
        is Action.Dial -> AndroidIntentShortcuts.openDeepLink(context, "tel:${action.number}")
        is Action.CloseApp -> closeAppViaShizuku(context, action.query)
        is Action.GlobalNav -> performGlobalNav(context, action.kind)
        is Action.Volume -> adjustVolume(context, action.mode)
        is Action.Flashlight -> setFlashlight(context, action.on)
        Action.ReadNotifications -> summarizeNotifications(context)
        is Action.RunMacro -> runCatching {
            val m = UiMacroStore.get(action.name)
                ?: throw IllegalArgumentException("Macro '${action.name}' not found.")
            UiMacroStore.recordRun(m.name)
            "Found macro '${m.name}' (${m.actionsJson.length} bytes). Use agent execution to run UI steps."
        }
    }

    private suspend fun closeAppViaShizuku(context: Context, query: String): Result<String> = runCatching {
        val apps = AndroidIntentShortcuts.listLaunchableApps(context)
        val match = AndroidIntentShortcuts.resolveAppPackageName(query, apps)
            ?: throw IllegalArgumentException("No app found matching '$query'.")
        val notReady = ShizukuShell.notReadyMessage()
        if (notReady != null) {
            throw IllegalStateException("Closing apps needs Shizuku: $notReady")
        }
        val cmd = "am force-stop ${match.second}"
        val verdict = DeviceSafetyPolicy.classifyShellCommand(cmd)
        if (verdict.blocked) {
            throw SecurityException("Blocked unsafe shell command.")
        }
        val proc = withContext(Dispatchers.IO) { ShizukuShell.start(cmd) }
        val exit = withContext(Dispatchers.IO) { proc.waitFor() }
        if (exit != 0) throw IllegalStateException("force-stop exited with $exit")
        "Closed ${match.first}."
    }

    private fun performGlobalNav(context: Context, kind: String): Result<String> = runCatching {
        if (kind == "home") return AndroidIntentShortcuts.launch(context, "home")
        val svc = AutomationAccessibilityService.instance
            ?: throw IllegalStateException("Accessibility service is not enabled.")
        val code = when (kind) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> throw IllegalArgumentException("Unknown nav action '$kind'.")
        }
        if (!svc.performGlobalAction(code)) {
            throw IllegalStateException("System rejected $kind action.")
        }
        "Done."
    }

    private fun adjustVolume(context: Context, mode: String): Result<String> = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (mode) {
            "up" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Volume up."
            }
            "down" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Volume down."
            }
            "mute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                "Muted."
            }
            "unmute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                "Unmuted."
            }
            else -> "Done."
        }
    }

    private fun setFlashlight(context: Context, on: Boolean): Result<String> = runCatching {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw IllegalStateException("No flashlight available.")
        cm.setTorchMode(camId, on)
        if (on) "Flashlight on." else "Flashlight off."
    }

    private fun summarizeNotifications(context: Context): Result<String> = runCatching {
        if (!PhoneAgentNotifications.isAccessEnabled(context)) {
            return@runCatching "Notification access is off. Enable it in Settings to read notifications."
        }
        val list = PhoneAgentNotifications.recent(limit = 5)
        if (list.isEmpty()) return@runCatching "No recent notifications."
        list.joinToString(". ") { n ->
            val app = n.packageName.substringAfterLast('.')
            "$app: ${n.title} ${n.text}".trim().take(120)
        }
    }
}
