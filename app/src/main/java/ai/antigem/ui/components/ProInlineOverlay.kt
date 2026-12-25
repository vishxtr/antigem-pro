package ai.antigem.ui.components

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.ipc.ProEventBus
import ai.antigem.data.jarvis.JarvisMcp
import ai.antigem.data.pro.QuotaWatcher
import ai.antigem.data.pro.SharedSessionStore
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.launch

/**
 * Compact inline AntiGem Pro HUD mounted in ChatScreen:
 * - Live Agent + Shared-Session Pill (top-end, left of the Bolt button) opening ControlHubSheet in 1 tap.
 * - Automatic Inline Quota-Exhausted Banner when `quota.hit` arrives on ProEventBus, offering 1-tap Switch & Resume.
 */
@Composable
fun ProInlineOverlay(
    boxScope: BoxScope,
    belowHeader: Modifier,
    activeChatId: String?,
    activeAgent: AgentKind?,
    onOpenHub: () -> Unit
) = with(boxScope) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val agent = activeAgent ?: AgentKind.AGY
    val cooldown = remember(agent, activeChatId) { QuotaWatcher.remainingCooldownSeconds(agent) }
    val session = remember(activeChatId) { activeChatId?.let { SharedSessionStore.findByChat(it) } }
    val linkedRuns = session?.runs?.size ?: 1

    var quotaHitAgent by remember { mutableStateOf<AgentKind?>(null) }
    LaunchedEffect(Unit) {
        ProEventBus.events.collect { ev ->
            when {
                ev.topic == "quota.hit" -> {
                    val name = ev.payload.substringBefore('|').uppercase()
                    val hitKind = runCatching { AgentKind.valueOf(name) }.getOrNull()
                    if (hitKind != null) quotaHitAgent = hitKind
                }
                ev.topic == "kill.requested" || ev.topic == "kill" -> {
                    quotaHitAgent = null
                }
            }
        }
    }

    // Compact Live Agent + Status Pill beside Bolt button
    Surface(
        onClick = onOpenHub,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
        modifier = belowHeader
            .align(Alignment.TopEnd)
            .padding(top = 8.dp, end = 56.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Text(
                text = agent.shortLabel() + if (linkedRuns > 1) " · ${linkedRuns}" else "",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (cooldown > 0L) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            )
            if (cooldown > 0L) {
                Spacer(Modifier.width(4.dp))
                Text("${cooldown}s", fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (session != null && session.runs.size > 1 && quotaHitAgent == null) {
        Surface(
            onClick = onOpenHub,
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.88f),
            modifier = belowHeader
                .align(Alignment.TopEnd)
                .padding(top = 42.dp, end = 12.dp)
        ) {
            Text(
                text = session.runs.takeLast(4).joinToString(" → ") { it.agent.shortLabel() },
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }

    // Inline Quota-Exhausted Banner when the active agent hits quota
    val hit = quotaHitAgent
    if (hit != null && hit == agent && !activeChatId.isNullOrBlank()) {
        val next = QuotaWatcher.nextFallback(hit)
        if (next != null) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                tonalElevation = 4.dp,
                shadowElevation = 4.dp,
                modifier = belowHeader
                    .align(Alignment.TopCenter)
                    .padding(top = 52.dp, start = 12.dp, end = 12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Icon(
                        Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "${hit.shortLabel()} quota hit",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = {
                            val appCtx = context.applicationContext
                            quotaHitAgent = null
                            Toast.makeText(appCtx, "Switching to ${next.shortLabel()}…", Toast.LENGTH_SHORT).show()
                            proActionScope.launch {
                                val msg = JarvisMcp.handoffFromUi(activeChatId, next, "quota_exhausted")
                                    .getOrElse { it.message ?: "Handoff failed" }
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Outlined.SwapHoriz, null, Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Use ${next.shortLabel()}", fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

private fun AgentKind.shortLabel(): String = when (this) {
    AgentKind.AGY -> "AGY"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.CLAUDE -> "Claude"
    AgentKind.CODEX -> "Codex"
    AgentKind.DSH -> "DSH"
    AgentKind.LOCAL -> "Local"
}
