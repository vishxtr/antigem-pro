package ai.antigem.data.pro

import org.json.JSONObject

/**
 * One-tap AntiGem Pro settings profiles tailored for Moto G54 5G workflows.
 * Applied through JarvisMcp's batch settings engine so every change is validated
 * and recorded in SettingsAuditLog for instant undo.
 */
object SettingsProfiles {

    data class Profile(
        val id: String,
        val name: String,
        val description: String,
        val settings: Map<String, String>
    )

    val builtIn = listOf(
        Profile(
            id = "coding_focus",
            name = "Coding Focus",
            description = "Quiet voice cues, compact screen, fast agent rhythm.",
            settings = mapOf(
                "jarvis_earcons" to "false",
                "jarvis_barge_in" to "true",
                "jarvis_continuous" to "true"
            )
        ),
        Profile(
            id = "voice_hands_free",
            name = "Voice Hands-Free",
            description = "Continuous silent listening with instant barge-in.",
            settings = mapOf(
                "jarvis_earcons" to "false",
                "jarvis_continuous" to "true",
                "jarvis_barge_in" to "true",
                "jarvis_followup" to "true"
            )
        ),
        Profile(
            id = "battery_saver",
            name = "Battery Saver",
            description = "Disables always-on continuous listening to save battery.",
            settings = mapOf(
                "jarvis_continuous" to "false",
                "jarvis_earcons" to "false"
            )
        )
    )

    fun find(idOrName: String): Profile? {
        val q = idOrName.trim().lowercase()
        return builtIn.firstOrNull { it.id == q || it.name.lowercase() == q }
    }

    fun toChangesJson(profile: Profile): JSONObject {
        val obj = JSONObject()
        profile.settings.forEach { (k, v) -> obj.put(k, v) }
        return obj
    }
}
