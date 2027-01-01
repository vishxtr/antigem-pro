package ai.antigem.ui.guard

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.guard.AntiproGuardEngine
import ai.antigem.data.guard.CapabilityProfile
import ai.antigem.data.guard.GuardAuditLog
import ai.antigem.data.guard.PendingApprovalQueue

/**
 * Isolated `antipro-guard` Mission Control card for the Control Hub (keeps upstream merges clean).
 * Surfaces:
 * - Color-coded Capability Profile Pill (`Reviewer` / `Builder` / `Deploy` / `Unrestricted`)
 * - FIFO `N Pending` approval queue pill (routes High Risk to [BiometricApprovalActivity])
 * - Inline `LoopGuard` stall escalation card (`Allow 3 More` / `Dismiss`)
 * - Expandable recent `guard_audit_log`
 */
@Composable
fun AntiproGuardCard() {
    val context = LocalContext.current
    val profile by AntiproGuardEngine.activeProfile.collectAsState()
    val pending by PendingApprovalQueue.pending.collectAsState()
    val stallPair by AntiproGuardEngine.activeStall.collectAsState()
    var showAudit by remember { mutableStateOf(false) }

    val accent = Color(profile.accentHex)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.55f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF15181E))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "antipro-guard · ${profile.label}",
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                if (pending.isNotEmpty()) {
                    Text(
                        "${pending.size} Pending",
                        color = Color(0xFFF59E0B),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .background(Color(0xFF1E222B), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }

            // Capability Profile Pill selector
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CapabilityProfile.entries.forEach { p ->
                    val pColor = Color(p.accentHex)
                    FilterChip(
                        selected = profile == p,
                        onClick = { AntiproGuardEngine.setProfile(p) },
                        label = { Text(p.label, fontSize = 11.sp, maxLines = 1) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = pColor.copy(alpha = 0.22f),
                            selectedLabelColor = pColor,
                            labelColor = Color(0xFFCBD5E1)
                        )
                    )
                }
            }

            // FIFO Head Approval Card (no stacked dialogs)
            pending.firstOrNull()?.let { head ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1E222B), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "${head.riskLevel.label.uppercase()}: ${head.summary}",
                        color = if (head.requireBiometric) Color(0xFFEF4444) else Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    head.impactPreview.take(2).forEach { line ->
                        Text(
                            line,
                            color = Color(0xFFCBD5E1),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { PendingApprovalQueue.resolve(head.requestId, false) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) { Text("Deny", fontSize = 11.sp, color = Color.White) }
                        Button(
                            onClick = {
                                if (head.requireBiometric) {
                                    try {
                                        context.startActivity(
                                            Intent(context, BiometricApprovalActivity::class.java)
                                                .putExtra(BiometricApprovalActivity.EXTRA_REQUEST_ID, head.requestId)
                                                .putExtra(BiometricApprovalActivity.EXTRA_SUMMARY, head.summary)
                                                .putStringArrayListExtra(
                                                    BiometricApprovalActivity.EXTRA_PREVIEW,
                                                    ArrayList(head.impactPreview)
                                                )
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    } catch (_: Throwable) {
                                        // Activity launch unavailable in restricted context
                                    }
                                } else {
                                    PendingApprovalQueue.resolve(head.requestId, true)
                                }
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (head.requireBiometric) Color(0xFFEF4444) else Color(0xFF22C55E)
                            )
                        ) {
                            Text(if (head.requireBiometric) "Biometric" else "Approve", fontSize = 11.sp, color = Color.White)
                        }
                    }
                }
            }

            // Inline LoopGuard Escalation Card
            stallPair?.let { (sessionId, stall) ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF2A1619), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "LoopGuard: ${stall.pattern.label}",
                        color = Color(0xFFFCA5A5),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(stall.suggestion, color = Color(0xFFE5E7EB), fontSize = 10.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { AntiproGuardEngine.dismissStall() },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) { Text("Dismiss", fontSize = 10.sp, color = Color.White) }
                        Button(
                            onClick = { AntiproGuardEngine.allowThreeMore(sessionId) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B))
                        ) { Text("Allow 3 More", fontSize = 10.sp, color = Color.Black) }
                    }
                }
            }

            // Live NotificationAutoTriage summary (EN + Hinglish + Hindi)
            val triageCounts = remember(pending.size, stallPair, showAudit) {
                val list = ai.antigem.data.automation.PhoneAgentNotifications.recent(limit = 40)
                val u = list.count { it.priority == ai.antigem.data.automation.NotificationAutoTriage.Priority.URGENT }
                val imp = list.count { it.priority == ai.antigem.data.automation.NotificationAutoTriage.Priority.IMPORTANT }
                val pr = list.count { it.priority == ai.antigem.data.automation.NotificationAutoTriage.Priority.LOW_PROMO }
                Triple(u, imp, pr)
            }
            Text(
                "Triage: ${triageCounts.first} urgent · ${triageCounts.second} important · ${triageCounts.third} promo",
                color = Color(0xFF94A3B8),
                fontSize = 10.sp
            )

            // Audit log toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val count = remember(pending.size, stallPair, showAudit) { GuardAuditLog.recent(20).size }
                Text(
                    "Audit Log: $count event(s)",
                    color = Color(0xFF94A3B8),
                    fontSize = 10.sp
                )
                TextButton(
                    onClick = { showAudit = !showAudit },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text(if (showAudit) "Hide" else "View", fontSize = 10.sp, color = accent)
                }
            }

            if (showAudit) {
                val items = remember(pending.size, stallPair) { GuardAuditLog.recent(6) }
                if (items.isEmpty()) {
                    Text("No guard events recorded yet.", color = Color(0xFF94A3B8), fontSize = 10.sp)
                } else {
                    items.forEach { rec ->
                        Text(
                            "[${rec.verdictKind}/${rec.riskLevel}] ${rec.summary}",
                            color = Color(0xFFCBD5E1),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
