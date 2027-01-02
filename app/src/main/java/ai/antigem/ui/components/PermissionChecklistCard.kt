package ai.antigem.ui.components

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.automation.PersonalIntegrationsHelper
import ai.antigem.data.x11.X11DesktopManager

/**
 * Isolated one-tap Permission & Readiness Checklist card for the Control Hub.
 * Shows live status for Calendar, Contacts, Notification Listener, Accessibility,
 * Write Settings, and X11 PulseAudio with direct deep-link buttons to grant each.
 */
@Composable
fun PermissionChecklistCard() {
    val context = LocalContext.current
    val x11 by X11DesktopManager.state.collectAsState()

    val hasCal = remember(context) { PersonalIntegrationsHelper.hasCalendarPermission(context) }
    val hasContacts = remember(context) { PersonalIntegrationsHelper.hasContactsPermission(context) }
    val hasSaf = remember(context) { PersonalIntegrationsHelper.persistedSafUris(context).isNotEmpty() }
    val hasWriteSettings = remember(context) {
        try { Settings.System.canWrite(context) } catch (_: Throwable) { false }
    }
    val hasNotif = remember(context) {
        try {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            enabled.contains(context.packageName)
        } catch (_: Throwable) { false }
    }
    val hasA11y = remember(context) {
        try {
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            enabled.contains(context.packageName)
        } catch (_: Throwable) { false }
    }

    val openIntent: (Intent) -> Unit = { intent ->
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {}
    }
    val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))

    data class PermRow(val label: String, val granted: Boolean, val onGrant: () -> Unit)
    val rows = listOf(
        PermRow("Accessibility", hasA11y) { openIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
        PermRow("Notifications", hasNotif) { openIntent(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
        PermRow("Calendar", hasCal) { openIntent(appSettings) },
        PermRow("Contacts", hasContacts) { openIntent(appSettings) },
        PermRow("Write Settings", hasWriteSettings) {
            openIntent(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}")))
        },
        PermRow("SAF Folders", hasSaf) { openIntent(appSettings) },
        PermRow("X11 Audio (Pulse)", x11.audioRunning) {
            if (x11.audioRunning) X11DesktopManager.stopAudio() else X11DesktopManager.startAudio()
        }
    )
    val grantedCount = rows.count { it.granted }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color(0xFF334155)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF15181E))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Permissions & Readiness", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    "$grantedCount/${rows.size} ready",
                    color = if (grantedCount == rows.size) Color(0xFF22C55E) else Color(0xFFF59E0B),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            rows.forEach { r ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${if (r.granted) "●" else "○"} ${r.label}",
                        color = if (r.granted) Color(0xFF22C55E) else Color(0xFFCBD5E1),
                        fontSize = 11.sp
                    )
                    TextButton(
                        onClick = r.onGrant,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(if (r.granted) "Open" else "Enable", fontSize = 10.sp, color = Color(0xFF38BDF8))
                    }
                }
            }
        }
    }
}
