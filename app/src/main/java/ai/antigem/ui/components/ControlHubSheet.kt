package ai.antigem.ui.components

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import ai.antigem.data.automation.TokenSavingsTracker
import ai.antigem.data.jarvis.JarvisMcp
import ai.antigem.data.jarvis.SettingsAuditLog
import ai.antigem.data.pro.QuotaWatcher
import ai.antigem.data.pro.SettingsApprovalStore
import ai.antigem.data.pro.SettingsProfiles
import ai.antigem.data.pro.SharedMemoryStore
import ai.antigem.data.pro.SharedSessionStore
import ai.antigem.data.teams.JarvisTeams
import ai.antigem.data.teams.TeamCore
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.launch

/**
 * Unified AntiGem Pro Control Hub (3 tabs):
 * - Agents & Quota: fallback priority order, Ask vs Auto-switch, live session timeline, one-tap handoff, Teams controls.
 * - Memory & Rules: unified skills 5/5 sync, editable ~/.agents/RULES.md, pinned/searchable shared memory.
 * - Profiles & Safety: live Token-Savings meter, one-tap Profiles, Security Approval grants, and Audit Log with Undo.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlHubSheet(
    activeChatId: String?,
    activeAgent: AgentKind?,
    initialTab: Int = 0,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedTab by remember { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var pendingPreset by remember { mutableStateOf<ai.antigem.data.pro.ProviderVaultPresets.Preset?>(null) }

    val fallbackOrder by QuotaWatcher.fallbackOrder.collectAsState()
    val autoSwitch by QuotaWatcher.autoSwitch.collectAsState()
    val memoryItems by SharedMemoryStore.items.collectAsState()
    val rulesText by SharedMemoryStore.rules.collectAsState()
    val grants by SettingsApprovalStore.grants.collectAsState()
    val teamsPaused = TeamCore.company.value.paused
    val sharedSession = remember(activeChatId) {
        activeChatId?.let { SharedSessionStore.findByChat(it) }
    }

    var editableRules by remember(rulesText) { mutableStateOf(rulesText) }
    var newMemKey by remember { mutableStateOf("") }
    var newMemContent by remember { mutableStateOf("") }
    var auditRefresh by remember { mutableIntStateOf(0) }
    var auditEntries by remember { mutableStateOf<List<SettingsAuditLog.Entry>>(emptyList()) }
    androidx.compose.runtime.LaunchedEffect(auditRefresh, selectedTab) {
        if (selectedTab == 2) {
            auditEntries = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                SettingsAuditLog.list(context, 12)
            }
        }
    }

    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current

    ModalBottomSheet(
        onDismissRequest = {
            focusManager.clearFocus()
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("AntiGem Pro Hub", fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(
                        text = sharedSession?.let { "Shared session: ${it.runs.size} linked run(s)" }
                            ?: "Agents, memory, safety, downloads & tools",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
                TextButton(onClick = {
                    focusManager.clearFocus()
                    onDismiss()
                }) { Text("Done", maxLines = 1, softWrap = false) }
            }

            Spacer(Modifier.height(8.dp))

            val hindiOn by ai.antigem.data.pro.ProHindiLabels.hindi.collectAsState()
            val dockTabs = remember { ai.antigem.data.pro.ProHindiLabels.quickDockTabs() }
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                dockTabs.forEach { d ->
                    val label = if (hindiOn) d.hi else d.en
                    val isSelected = when (d) {
                        ai.antigem.data.pro.ProHindiLabels.DockTab.HOME -> selectedTab == 0
                        ai.antigem.data.pro.ProHindiLabels.DockTab.WORK -> selectedTab == 1
                        ai.antigem.data.pro.ProHindiLabels.DockTab.LIVE -> selectedTab == 2
                        ai.antigem.data.pro.ProHindiLabels.DockTab.MORE -> selectedTab == 3
                        else -> false
                    }
                    Surface(
                        modifier = Modifier.weight(1f).clickable {
                            focusManager.clearFocus()
                            when (d) {
                                ai.antigem.data.pro.ProHindiLabels.DockTab.HOME -> selectedTab = 0
                                ai.antigem.data.pro.ProHindiLabels.DockTab.CHAT -> onDismiss()
                                ai.antigem.data.pro.ProHindiLabels.DockTab.LIVE -> selectedTab = 2
                                ai.antigem.data.pro.ProHindiLabels.DockTab.WORK -> selectedTab = 1
                                ai.antigem.data.pro.ProHindiLabels.DockTab.MORE -> selectedTab = 3
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = label,
                            fontSize = 11.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                    }
                }
            }
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(selected = selectedTab == 0, onClick = { focusManager.clearFocus(); selectedTab = 0 }, text = { Text(if (hindiOn) "एजेंट" else "Agents", fontSize = 12.sp, maxLines = 1, softWrap = false) })
                Tab(selected = selectedTab == 1, onClick = { focusManager.clearFocus(); selectedTab = 1 }, text = { Text(if (hindiOn) "मेमोरी" else "Memory", fontSize = 12.sp, maxLines = 1, softWrap = false) })
                Tab(selected = selectedTab == 2, onClick = { focusManager.clearFocus(); selectedTab = 2 }, text = { Text(if (hindiOn) "सुरक्षा" else "Safety", fontSize = 12.sp, maxLines = 1, softWrap = false) })
                Tab(selected = selectedTab == 3, onClick = { focusManager.clearFocus(); selectedTab = 3 }, text = { Text(if (hindiOn) "टूल्स" else "Tools", fontSize = 12.sp, maxLines = 1, softWrap = false) })
            }

            Spacer(Modifier.height(12.dp))

            when (selectedTab) {
                0 -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f)
                ) {
                    item {
                        val pendingFailover by ai.antigem.data.pro.QuotaFailoverCoordinator.pendingFailover.collectAsState()
                        pendingFailover?.let { plan ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        "Quota limit on ${plan.fromAgent.displayName()} → ${plan.toAgent.displayName()}",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Text(
                                        plan.reason,
                                        fontSize = 11.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilledTonalButton(onClick = {
                                            val appCtx = context.applicationContext
                                            val target = plan.toAgent
                                            val cid = plan.chatId
                                            ai.antigem.data.pro.QuotaFailoverCoordinator.dismissPending()
                                            onDismiss()
                                            proActionScope.launch {
                                                val msg = JarvisMcp.handoffFromUi(cid, target, "quota_failover_banner")
                                                    .getOrElse { it.message ?: "Failover failed" }
                                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }) { Text("Switch to ${plan.toAgent.displayName()}", fontSize = 11.sp) }
                                        TextButton(onClick = {
                                            ai.antigem.data.pro.QuotaFailoverCoordinator.dismissPending()
                                        }) { Text("Dismiss", fontSize = 11.sp) }
                                    }
                                }
                            }
                        }
                    }
                    if (!activeChatId.isNullOrBlank()) {
                        item {
                            Text(
                                "Quick Switch Mid-Session (1 tap, keeps context)",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(4.dp))
                            androidx.compose.foundation.layout.FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                val quickTargets = listOf(
                                    AgentKind.AGY to "AGY",
                                    AgentKind.OPENCODE to "OpenCode",
                                    AgentKind.CLAUDE to "Claude",
                                    AgentKind.CODEX to "Codex",
                                    AgentKind.DSH to "DSH"
                                )
                                quickTargets.forEach { (kind, label) ->
                                    val isCurrent = kind == activeAgent
                                    if (isCurrent) {
                                        Button(
                                            onClick = {},
                                            enabled = false
                                        ) { Text("$label •", fontSize = 11.sp, maxLines = 1) }
                                    } else {
                                        FilledTonalButton(
                                            onClick = {
                                                val appCtx = context.applicationContext
                                                Toast.makeText(appCtx, "Switching to $label…", Toast.LENGTH_SHORT).show()
                                                onDismiss()
                                                proActionScope.launch {
                                                    val msg = JarvisMcp.handoffFromUi(activeChatId, kind, "quick_chip")
                                                        .getOrElse { it.message ?: "Handoff failed" }
                                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                        Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            }
                                        ) { Text(label, fontSize = 11.sp, maxLines = 1) }
                                    }
                                }
                            }
                        }
                    }

                    if (sharedSession != null && sharedSession.runs.size > 1) {
                        item {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    Text("Session Timeline", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        sharedSession.runs.joinToString(" → ") { it.agent.displayName() },
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        }
                    }

                    item {
                        Card(shape = RoundedCornerShape(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Auto-switch on quota limit", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text(
                                        if (autoSwitch) "Hands off automatically to next healthy agent"
                                        else "Asks first via inline confirmation",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = autoSwitch,
                                    onCheckedChange = { QuotaWatcher.setAutoSwitch(context, it) }
                                )
                            }
                        }
                    }

                    item {
                        Text(
                            "Fallback Priority Order (tap ↑/↓ or Switch)",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    items(fallbackOrder, key = { it.name }) { kind ->
                        val idx = fallbackOrder.indexOf(kind)
                        val cooldown = QuotaWatcher.remainingCooldownSeconds(kind)
                        val isCurrent = kind == activeAgent
                        Card(shape = RoundedCornerShape(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("${idx + 1}.", fontWeight = FontWeight.Bold, modifier = Modifier.width(22.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        kind.displayName() + if (isCurrent) " (active)" else "",
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                        fontSize = 14.sp
                                    )
                                    Text(
                                        if (cooldown == 0L) "Ready" else "Cooldown ${cooldown}s",
                                        fontSize = 11.sp,
                                        color = if (cooldown == 0L) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                    )
                                }
                                IconButton(
                                    enabled = idx > 0,
                                    onClick = {
                                        val m = fallbackOrder.toMutableList()
                                        m.add(idx - 1, m.removeAt(idx))
                                        QuotaWatcher.setFallbackOrder(context, m)
                                    }
                                ) { Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move up", modifier = Modifier.size(18.dp)) }
                                IconButton(
                                    enabled = idx < fallbackOrder.lastIndex,
                                    onClick = {
                                        val m = fallbackOrder.toMutableList()
                                        m.add(idx + 1, m.removeAt(idx))
                                        QuotaWatcher.setFallbackOrder(context, m)
                                    }
                                ) { Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move down", modifier = Modifier.size(18.dp)) }
                                if (!activeChatId.isNullOrBlank() && !isCurrent) {
                                    FilledTonalButton(
                                        onClick = {
                                            val appCtx = context.applicationContext
                                            Toast.makeText(appCtx, "Switching to ${kind.displayName()}…", Toast.LENGTH_SHORT).show()
                                            onDismiss()
                                            proActionScope.launch {
                                                val msg = JarvisMcp.handoffFromUi(activeChatId, kind, "hub_switch")
                                                    .getOrElse { it.message ?: "Handoff failed" }
                                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Outlined.SwapHoriz, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Use", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }

                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    val msg = JarvisTeams.applyBlueprint(context).getOrElse { it.message ?: "Failed" }
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            ) {
                                Icon(Icons.Outlined.Groups, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Omega Squad", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                            }
                            FilledTonalButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    val msg = JarvisTeams.setPaused(!teamsPaused).getOrElse { it.message ?: "Failed" }
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            ) {
                                Text(if (teamsPaused) "Resume Teams" else "Pause Teams", maxLines = 1, fontSize = 12.sp)
                            }
                        }
                    }

                    item {
                        val ipcUp = ai.antigem.data.ipc.UnixIpcServer.isRunning()
                        val evTotal = ai.antigem.data.ipc.ProEventBus.totalPublished()
                        val leases = ai.antigem.data.ipc.FileLeaseManager.list()
                        Card(shape = RoundedCornerShape(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "IPC Bus (${if (ipcUp) "AF_UNIX ready" else "in-process"})",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        "Events: $evTotal · Active file leases: ${leases.size}",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (leases.isNotEmpty()) {
                                    TextButton(onClick = {
                                        val n = ai.antigem.data.ipc.FileLeaseManager.releaseAll()
                                        Toast.makeText(context, "Released $n lock(s)", Toast.LENGTH_SHORT).show()
                                    }) {
                                        Text("Unlock All", fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }

                    item {
                        val home = remember { ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context) }
                        var voice by remember { mutableStateOf<ai.antigem.data.jarvis.VoiceEngineRouter.Status?>(null) }
                        androidx.compose.runtime.LaunchedEffect(home) {
                            voice = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                ai.antigem.data.jarvis.VoiceEngineRouter.status(home)
                            }
                        }
                        val providerCount by ai.antigem.data.pro.ProviderVault.providers.collectAsState()
                        val rustLabel = remember { ai.antigem.data.pro.AntiproRustCore.version() }
                        var showAddProvider by remember { mutableStateOf(false) }
                        var pId by remember { mutableStateOf("") }
                        var pUrl by remember { mutableStateOf("") }
                        var pModel by remember { mutableStateOf("") }
                        androidx.compose.runtime.LaunchedEffect(pendingPreset) {
                            val pr = pendingPreset ?: return@LaunchedEffect
                            pId = pr.id
                            pUrl = pr.baseUrl
                            pModel = pr.model
                            showAddProvider = true
                            pendingPreset = null
                        }
                        var pKey by remember { mutableStateOf("") }
                        Card(shape = RoundedCornerShape(12.dp)) {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(voice?.activeTier?.label ?: "Tier C · Silent Android Speech + Lexicon", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                        Text(
                                            "Lexicon: ${voice?.lexiconRuleCount ?: 0} · Providers: ${providerCount.size} · $rustLabel",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Row {
                                        TextButton(onClick = { showAddProvider = !showAddProvider }) {
                                            Text(if (showAddProvider) "Hide" else "+ Provider", fontSize = 11.sp)
                                        }
                                        if (providerCount.isNotEmpty()) {
                                            TextButton(onClick = {
                                                val msg = ai.antigem.data.pro.ProviderVault.exportAllAgents(home, context)
                                                    .getOrElse { it.message ?: "Sync failed" }
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            }) {
                                                Text("Sync", fontSize = 11.sp)
                                            }
                                        }
                                    }
                                }
                                if (showAddProvider) {
                                    Spacer(Modifier.height(6.dp))
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        ai.antigem.data.pro.ProviderVaultPresets.ALL.forEach { preset ->
                                            TextButton(
                                                onClick = {
                                                    pId = preset.id
                                                    pUrl = preset.baseUrl
                                                    pModel = preset.model
                                                    Toast.makeText(context, "Loaded preset: ${preset.name}", Toast.LENGTH_SHORT).show()
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Text(preset.name, fontSize = 10.sp)
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedTextField(
                                            value = pId, onValueChange = { pId = it },
                                            placeholder = { Text("id (openrouter)", fontSize = 11.sp) },
                                            singleLine = true, modifier = Modifier.weight(0.45f)
                                        )
                                        OutlinedTextField(
                                            value = pModel, onValueChange = { pModel = it },
                                            placeholder = { Text("model id", fontSize = 11.sp) },
                                            singleLine = true, modifier = Modifier.weight(0.55f)
                                        )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    OutlinedTextField(
                                        value = pUrl, onValueChange = { pUrl = it },
                                        placeholder = { Text("Base URL (https://...)", fontSize = 11.sp) },
                                        singleLine = true, modifier = Modifier.fillMaxWidth()
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    OutlinedTextField(
                                        value = pKey, onValueChange = { pKey = it },
                                        placeholder = { Text("API Key (app-private only, never synced to GitHub)", fontSize = 11.sp) },
                                        singleLine = true, modifier = Modifier.fillMaxWidth()
                                    )
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        Button(
                                            enabled = pId.isNotBlank() && pUrl.isNotBlank() && pModel.isNotBlank(),
                                            onClick = {
                                                ai.antigem.data.pro.ProviderVault.save(context, pId, pId, pUrl, pModel, pKey)
                                                val msg = ai.antigem.data.pro.ProviderVault.exportAllAgents(home, context)
                                                    .getOrElse { it.message ?: "Saved" }
                                                pId = ""; pUrl = ""; pModel = ""; pKey = ""; showAddProvider = false
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            }
                                        ) { Text("Save & Sync CLIs", fontSize = 11.sp) }
                                    }
                                }
                                if (providerCount.isNotEmpty()) {
                                    Spacer(Modifier.height(4.dp))
                                    providerCount.forEach { p ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    "${p.id} · ${p.model}" + if (p.hasApiKey) " • key" else "",
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    p.baseUrl,
                                                    fontSize = 10.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            IconButton(
                                                onClick = {
                                                    ai.antigem.data.pro.ProviderVault.delete(context, p.id)
                                                    Toast.makeText(context, "Removed ${p.id}", Toast.LENGTH_SHORT).show()
                                                }
                                            ) {
                                                Icon(Icons.Outlined.Delete, contentDescription = "Delete provider", modifier = Modifier.size(16.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        val swarm by ai.antigem.data.pro.SwarmBoard.state.collectAsState()
                        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                var showStartSwarm by remember { mutableStateOf(false) }
                                var swarmGoal by remember { mutableStateOf("") }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = if (swarm.active) "Swarm: ${swarm.title}" else "Universal Swarm Board (OpenCode + All 5 CLIs)",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${swarm.workers.size}/${ai.antigem.data.pro.SwarmBoard.MAX_WORKERS} workers · ${swarm.messages.size} msgs · TOON compact IPC",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Row {
                                        TextButton(onClick = { showStartSwarm = !showStartSwarm }) {
                                            Text(if (showStartSwarm) "Hide" else "+ Start", fontSize = 11.sp)
                                        }
                                        TextButton(onClick = {
                                            val toon = ai.antigem.data.pro.SwarmBoard.toToonSummary()
                                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(toon))
                                            Toast.makeText(context, "Copied compact TOON board", Toast.LENGTH_SHORT).show()
                                        }) { Text("TOON", fontSize = 11.sp) }
                                        if (swarm.active || swarm.workers.isNotEmpty()) {
                                            TextButton(onClick = {
                                                ai.antigem.data.pro.SwarmBoard.updateWorkerStatus("w-ver", ai.antigem.data.pro.SwarmBoard.WorkerStatus.DONE, "verified via Hub")
                                                ai.antigem.data.pro.SwarmBoard.postMessage("w-ver", "DONE|@coordinator|VERIFIED|diff & status checked")
                                                Toast.makeText(context, "Verifier marked DONE on board", Toast.LENGTH_SHORT).show()
                                            }) { Text("Verify", fontSize = 11.sp) }
                                            TextButton(onClick = {
                                                val n = ai.antigem.data.pro.SwarmBoard.cancelAll("user_hub_stop")
                                                Toast.makeText(context, "Stopped $n active worker(s)", Toast.LENGTH_SHORT).show()
                                            }) { Text("Stop", fontSize = 11.sp) }
                                        }
                                    }
                                }
                                if (showStartSwarm) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedTextField(
                                            value = swarmGoal,
                                            onValueChange = { swarmGoal = it },
                                            placeholder = { Text("Swarm task goal…", fontSize = 11.sp, maxLines = 1) },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Button(
                                            enabled = swarmGoal.isNotBlank(),
                                            onClick = {
                                                val g = swarmGoal.trim()
                                                ai.antigem.data.pro.SwarmBoard.startSwarm(g.take(60), "coordinator", g)
                                                ai.antigem.data.pro.SwarmBoard.upsertWorker("w-code", "opencode", "coder", g.take(80))
                                                ai.antigem.data.pro.SwarmBoard.upsertWorker(
                                                    "w-ver",
                                                    "claude",
                                                    "verifier",
                                                    "Verify diff & tests",
                                                    status = ai.antigem.data.pro.SwarmBoard.WorkerStatus.WAITING
                                                )
                                                swarmGoal = ""
                                                showStartSwarm = false
                                                Toast.makeText(context, "Swarm started (coordinator + opencode + verifier)", Toast.LENGTH_SHORT).show()
                                            }
                                        ) { Text("Go", fontSize = 11.sp) }
                                    }
                                }
                                if (swarm.workers.isNotEmpty()) {
                                    swarm.workers.take(6).forEach { w ->
                                        Text(
                                            text = "• ${w.id} [${w.agent}/${w.role}] ${w.status.name}" +
                                                if (w.branch.isNotBlank()) " (${w.branch})" else "",
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (swarm.messages.isNotEmpty()) {
                                    swarm.messages.takeLast(3).forEach { msg ->
                                        Text(
                                            text = "#${msg.seq} ${msg.from}→${msg.to}: ${msg.body}",
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f)
                ) {
                    item {
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    val msg = JarvisMcp.syncSharedSkillsFromUi(context).getOrElse { it.message ?: "Failed" }
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        ) {
                            Icon(Icons.Outlined.Sync, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Sync Skills Across All 5 Agents")
                        }
                    }

                    item {
                        Text("Shared Rulebook (~/.agents/RULES.md)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        OutlinedTextField(
                            value = editableRules,
                            onValueChange = { editableRules = it },
                            placeholder = { Text("Rules injected into every agent handoff…") },
                            minLines = 3,
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = {
                                SharedMemoryStore.setRules(editableRules)
                                Toast.makeText(context, "Saved shared RULES.md", Toast.LENGTH_SHORT).show()
                            }) { Text("Save Rules") }
                        }
                    }

                    item {
                        HorizontalDivider()
                        Spacer(Modifier.height(6.dp))
                        Text("Add Shared Memory Fact (${memoryItems.size} stored)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = newMemKey,
                                onValueChange = { newMemKey = it },
                                placeholder = { Text("Key") },
                                singleLine = true,
                                modifier = Modifier.weight(0.38f)
                            )
                            OutlinedTextField(
                                value = newMemContent,
                                onValueChange = { newMemContent = it },
                                placeholder = { Text("Fact or decision…") },
                                singleLine = true,
                                modifier = Modifier.weight(0.62f)
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Button(
                                enabled = newMemKey.isNotBlank() && newMemContent.isNotBlank(),
                                onClick = {
                                    SharedMemoryStore.put(newMemKey, newMemContent, pinned = true, sourceAgent = "user")
                                    newMemKey = ""
                                    newMemContent = ""
                                    Toast.makeText(context, "Saved to shared memory", Toast.LENGTH_SHORT).show()
                                }
                            ) {
                                Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Add")
                            }
                        }
                    }

                    items(memoryItems, key = { it.id }) { m ->
                        Card(shape = RoundedCornerShape(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        (if (m.pinned) "[PIN] " else "") + m.key,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                    Text(m.content, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(onClick = { SharedMemoryStore.togglePin(m.id) }) {
                                    Icon(Icons.Outlined.PushPin, "Pin", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { SharedMemoryStore.delete(m.id) }) {
                                    Icon(Icons.Outlined.Delete, "Delete", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }

                    item {
                        var heard by remember { mutableStateOf("") }
                        var fixTo by remember { mutableStateOf("") }
                        HorizontalDivider()
                        Spacer(Modifier.height(6.dp))
                        Text("Add Voice Auto-Correction", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = heard, onValueChange = { heard = it },
                                placeholder = { Text("Misheard") }, singleLine = true,
                                modifier = Modifier.weight(0.5f)
                            )
                            OutlinedTextField(
                                value = fixTo, onValueChange = { fixTo = it },
                                placeholder = { Text("Exact word") }, singleLine = true,
                                modifier = Modifier.weight(0.5f)
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(
                                enabled = heard.isNotBlank() && fixTo.isNotBlank(),
                                onClick = {
                                    ai.antigem.data.jarvis.VoiceLexiconFixer.addRule(heard, fixTo)
                                    heard = ""; fixTo = ""
                                    Toast.makeText(context, "Saved voice correction", Toast.LENGTH_SHORT).show()
                                }
                            ) { Text("Save Correction") }
                        }
                    }
                }

                2 -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f)
                ) {
                    item {
                        val rustVer = remember { ai.antigem.data.pro.AntiproRustCore.version() }
                        val home = remember { ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context) }
                        var health by remember {
                            mutableStateOf(
                                ai.antigem.data.automation.DeviceHealthWatchdog.HealthReport(
                                    freeBytes = -1L,
                                    storageLevel = ai.antigem.data.automation.DeviceHealthWatchdog.StorageLevel.OK,
                                    accessibilityEnabled = false,
                                    shizukuAlive = false
                                )
                            )
                        }
                        var droppedLow by remember { mutableStateOf(0L) }
                        var vadLabel by remember { mutableStateOf("…") }
                        var modelsLine by remember { mutableStateOf("Models: …") }
                        var bloodLine by remember { mutableStateOf("Blood: …") }
                        androidx.compose.runtime.LaunchedEffect(auditRefresh) {
                            val h = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                ai.antigem.data.automation.DeviceHealthWatchdog.inspect(context)
                            }
                            val v = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                ai.antigem.data.voice.OnnxVadAdapter.inspect(home).activeEngineLabel()
                            }
                            val m = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                ai.antigem.data.pro.LocalModelRegistry.summaryLine(home)
                            }
                            val b = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                ai.antigem.data.pro.BloodBrowserMcpHelper.statusLine(home)
                            }
                            health = h
                            droppedLow = ai.antigem.data.ipc.ProEventBus.droppedCount()
                            vadLabel = v
                            modelsLine = m
                            bloodLine = b
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Core & Security Status", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                        Text(
                                            "$rustVer · Keystore AES-GCM · Localhost HTTP",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${health.formatCompact()} · IPC drop: $droppedLow",
                                            fontSize = 11.sp,
                                            color = if (health.storageLevel == ai.antigem.data.automation.DeviceHealthWatchdog.StorageLevel.CRITICAL)
                                                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        val rtkStats by ai.antigem.data.pro.ToolOutputTrimmer.stats.collectAsState()
                                        val rtkTokens = rtkStats.estimatedTokensSaved
                                        val rtkCmds = rtkStats.commandsCompressed
                                        val vaultEntries by ai.antigem.data.pro.ProviderVault.providers.collectAsState()
                                        var geminiKey by remember { mutableStateOf<String?>(null) }
                                        androidx.compose.runtime.LaunchedEffect(vaultEntries) {
                                            geminiKey = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                ai.antigem.data.pro.ProviderVault.findGeminiApiKey(context)
                                            }
                                        }
                                        var liveSession by remember { mutableStateOf<ai.antigem.data.voice.GeminiLiveSession?>(null) }
                                        var liveActive by remember { mutableStateOf(false) }
                                        Text(
                                            "RTK saved: ~${rtkTokens} tok (${rtkCmds} cmds) · VAD: $vadLabel",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            "$modelsLine · $bloodLine · Presets: ${ai.antigem.data.pro.ProviderVaultPresets.ALL.size}",
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        val proClip = androidx.compose.ui.platform.LocalClipboardManager.current
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TextButton(
                                                onClick = {
                                                    scope.launch {
                                                        val (json, registered) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                            val binPath = ai.antigem.data.pro.BloodBrowserMcpHelper.defaultBinaryFile(home).absolutePath
                                                            val cfgJson = ai.antigem.data.pro.BloodBrowserMcpHelper.buildMcpConfigJson(binPath)
                                                            val reg = ai.antigem.data.pro.BloodBrowserMcpHelper.ensureDefaultMcpConfig(home)
                                                            cfgJson to reg
                                                        }
                                                        proClip.setText(androidx.compose.ui.text.AnnotatedString(json))
                                                        val note = if (registered) "Blood MCP registered & copied" else "Copied Blood MCP (install 26 MB bin first)"
                                                        Toast.makeText(context, note, Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text("Copy Blood MCP", fontSize = 10.sp)
                                            }
                                            TextButton(
                                                onClick = {
                                                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                                                    val guide = ai.antigem.data.pro.LocalModelRegistry.installGuideText(home)
                                                    proClip.setText(androidx.compose.ui.text.AnnotatedString(guide))
                                                    Toast.makeText(context, "Copied optional model paths", Toast.LENGTH_SHORT).show()
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text("Model Paths", fontSize = 10.sp)
                                            }
                                        }
                                        val currentGeminiKey = geminiKey
                                        if (!currentGeminiKey.isNullOrBlank()) {
                                            TextButton(onClick = {
                                                val appCtx = context.applicationContext
                                                if (liveActive) {
                                                    liveSession?.stop()
                                                    liveSession = null
                                                    liveActive = false
                                                    Toast.makeText(appCtx, "Gemini Live stopped", Toast.LENGTH_SHORT).show()
                                                } else {
                                                    val s = ai.antigem.data.voice.GeminiLiveSession(appCtx, currentGeminiKey)
                                                    val ok = s.start(
                                                        onError = { err ->
                                                            proActionScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                                                                liveActive = false
                                                                Toast.makeText(appCtx, "Live: $err", Toast.LENGTH_SHORT).show()
                                                            }
                                                        }
                                                    )
                                                    if (ok) {
                                                        liveSession = s
                                                        liveActive = true
                                                        Toast.makeText(appCtx, "Gemini Live WSS started (beep-free)", Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            }) {
                                                Text(
                                                    if (liveActive) "■ Stop Gemini Live (WSS)" else "● Start Gemini Live (BYOK WSS)",
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                    androidx.compose.material3.Button(
                                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.error,
                                            contentColor = MaterialTheme.colorScheme.onError
                                        ),
                                        onClick = {
                                            val stopped = ai.antigem.data.pro.SwarmBoard.cancelAll("user_control_hub_kill_switch")
                                            ai.antigem.data.ipc.ProEventBus.publish(
                                                "kill.requested",
                                                "user_control_hub_kill_switch|swarm_cancelled=$stopped",
                                                "ui"
                                            )
                                            SettingsApprovalStore.revokeAll(context)
                                            auditRefresh++
                                            Toast.makeText(context, "Stopped all ($stopped swarm workers) & revoked grants", Toast.LENGTH_SHORT).show()
                                        }
                                    ) { Text("STOP ALL", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                                }
                                if (!health.accessibilityEnabled) {
                                    TextButton(onClick = {
                                        ai.antigem.data.automation.DeviceHealthWatchdog.openAccessibilitySettings(context)
                                    }) { Text("Enable Accessibility Service →", fontSize = 11.sp) }
                                }
                                var bargeInOn by remember { mutableStateOf(ai.antigem.data.voice.FullDuplexBargeInMonitor.enabled) }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        "Continuous talk barge-in (interrupt mid-speech)",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Switch(
                                        checked = bargeInOn,
                                        onCheckedChange = {
                                            bargeInOn = it
                                            ai.antigem.data.voice.FullDuplexBargeInMonitor.setEnabled(context, it)
                                            Toast.makeText(
                                                context,
                                                if (it) "Full-duplex barge-in ON" else "Full-duplex barge-in OFF",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    )
                                }
                            }
                        }
                    }

                    item {
                        var agentRefresh by remember { mutableIntStateOf(0) }
                        val notifEnabled = remember(agentRefresh) {
                            ai.antigem.data.automation.PhoneAgentNotifications.isAccessEnabled(context)
                        }
                        val shizukuReady = remember(agentRefresh) {
                            ai.antigem.data.adb.ShizukuShell.notReadyMessage() == null
                        }
                        val a11yReady = remember(agentRefresh) {
                            ai.antigem.data.automation.AutomationAccessibilityService.instance != null
                        }
                        val macroCount = remember(agentRefresh) {
                            ai.antigem.data.automation.UiMacroStore.list().size
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "Full-Phone Agent (Zero-Screenshot Fast Path)",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    "Accessibility: ${if (a11yReady) "ON" else "OFF"} · " +
                                        "Shizuku: ${if (shizukuReady) "READY" else "OFF"} · " +
                                        "Notifications: ${if (notifEnabled) "ON" else "OFF"} · " +
                                        "Macros: $macroCount",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = {
                                            ai.antigem.data.automation.AndroidIntentShortcuts.launch(context, "notification_access")
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            if (notifEnabled) "Notif Access ✓" else "Notif Access",
                                            fontSize = 11.sp,
                                            maxLines = 1
                                        )
                                    }
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = {
                                            ai.antigem.data.automation.AndroidIntentShortcuts.launch(context, "accounts")
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text("Accounts", fontSize = 11.sp, maxLines = 1)
                                    }
                                    TextButton(
                                        onClick = { agentRefresh++ },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) {
                                        Text("Refresh", fontSize = 11.sp, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }

                    item {
                        val hwCfg by ai.antigem.data.pro.HardwareControlStore.config.collectAsState()
                        val chipColors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                        )
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Hardware & Mic Tuning",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        "Allow Jarvis to self-tune hardware",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Switch(
                                        checked = hwCfg.selfTuneAllowed,
                                        onCheckedChange = {
                                            ai.antigem.data.pro.HardwareControlStore.setKey("self_tune_allowed", it.toString(), fromAgent = false)
                                        }
                                    )
                                }
                                Text(
                                    "Mic Gain: ${"%.2f".format(hwCfg.micGain)}x · Noise floor: ${"%.4f".format(ai.antigem.data.pro.HardwareControlStore.ambientNoiseFloor())} · Decode: ${ai.antigem.data.pro.TinyAsrJni.lastDecodeMs.collectAsState().value.let { if (it > 0) "${it}ms" else "—" }}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    "Voice Pipeline Preset",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    ai.antigem.data.pro.HardwareControlStore.VoicePipelinePreset.entries.forEach { preset ->
                                        androidx.compose.material3.FilterChip(
                                            selected = hwCfg.voicePreset == preset,
                                            onClick = { ai.antigem.data.pro.HardwareControlStore.applyVoicePreset(preset) },
                                            label = { Text(preset.label, fontSize = 9.sp, maxLines = 1) },
                                            colors = chipColors,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                                Text(
                                    "Mic Source & DSP",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ai.antigem.data.pro.HardwareControlStore.AudioSourceMode.entries.forEach { src ->
                                        androidx.compose.material3.FilterChip(
                                            selected = hwCfg.audioSource == src,
                                            onClick = { ai.antigem.data.pro.HardwareControlStore.setKey("audio_source", src.name) },
                                            label = { Text(src.label, fontSize = 10.sp, maxLines = 1) },
                                            colors = chipColors
                                        )
                                    }
                                }
                                androidx.compose.material3.Slider(
                                    value = hwCfg.micGain,
                                    onValueChange = {
                                        ai.antigem.data.pro.HardwareControlStore.setKey("mic_gain", it.toString(), fromAgent = false)
                                    },
                                    valueRange = 0.5f..4.0f
                                )
                                Text(
                                    "Short Turn Silence: ${hwCfg.shortTurnSilenceMs}ms",
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                androidx.compose.material3.Slider(
                                    value = hwCfg.shortTurnSilenceMs.toFloat(),
                                    onValueChange = {
                                        ai.antigem.data.pro.HardwareControlStore.setKey("short_turn_silence_ms", it.toLong().toString(), fromAgent = false)
                                    },
                                    valueRange = 240f..1200f
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    androidx.compose.material3.FilterChip(
                                        selected = hwCfg.agcEnabled,
                                        onClick = { ai.antigem.data.pro.HardwareControlStore.setKey("agc_enabled", (!hwCfg.agcEnabled).toString()) },
                                        label = { Text("AGC", fontSize = 10.sp) },
                                        colors = chipColors
                                    )
                                    androidx.compose.material3.FilterChip(
                                        selected = hwCfg.nsEnabled,
                                        onClick = { ai.antigem.data.pro.HardwareControlStore.setKey("ns_enabled", (!hwCfg.nsEnabled).toString()) },
                                        label = { Text("NS", fontSize = 10.sp) },
                                        colors = chipColors
                                    )
                                    androidx.compose.material3.FilterChip(
                                        selected = hwCfg.aecEnabled,
                                        onClick = { ai.antigem.data.pro.HardwareControlStore.setKey("aec_enabled", (!hwCfg.aecEnabled).toString()) },
                                        label = { Text("AEC", fontSize = 10.sp) },
                                        colors = chipColors
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ai.antigem.data.pro.HardwareControlStore.PerfProfile.entries.forEach { p ->
                                        androidx.compose.material3.FilterChip(
                                            selected = hwCfg.perfProfile == p,
                                            onClick = { ai.antigem.data.pro.HardwareControlStore.applyProfile(p) },
                                            label = { Text(p.label, fontSize = 10.sp, maxLines = 1) },
                                            colors = chipColors
                                        )
                                    }
                                }
                                var showJarvisHud by remember { mutableStateOf(false) }
                                if (showJarvisHud) {
                                    JarvisHudSheet(onDismiss = { showJarvisHud = false })
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Button(
                                        onClick = { showJarvisHud = true },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("Jarvis HUD", fontSize = 11.sp, maxLines = 1) }
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = {
                                            val res = ai.antigem.data.pro.HardwareControlStore.autoCalibrate()
                                            Toast.makeText(context, res.getOrElse { it.message ?: "Failed" }, Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("Calibrate", fontSize = 11.sp, maxLines = 1) }
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = {
                                            ai.antigem.data.pro.HardwareControlStore.openWriteSettingsScreen(context)
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("Brightness", fontSize = 10.sp, maxLines = 1) }
                                    TextButton(
                                        onClick = {
                                            ai.antigem.data.pro.HardwareControlStore.resetDefaults()
                                            Toast.makeText(context, "Hardware reset to defaults", Toast.LENGTH_SHORT).show()
                                        },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                                    ) { Text("Reset", fontSize = 11.sp, maxLines = 1) }
                                }
                            }
                        }
                    }

                    item {
                        val harnessClip = androidx.compose.ui.platform.LocalClipboardManager.current
                        val baselineFile = remember { java.io.File(context.filesDir, "antipro_harness_baseline.txt") }
                        var lastBaselineMs by remember { mutableStateOf(ai.antigem.data.pro.AntiProHarness.loadBaselineMs(baselineFile)) }
                        var harnessSummary by remember {
                            mutableStateOf(ai.antigem.data.pro.AntiProHarness.lastReport?.summaryLine(lastBaselineMs) ?: "Not run yet")
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "Universal App Harness (Voice · Agent · Web · Security · IDE)",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    harnessSummary,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            val r = ai.antigem.data.pro.AntiProHarness.run("quick")
                                            harnessSummary = r.summaryLine(lastBaselineMs)
                                            lastBaselineMs = r.totalDurationMs
                                            ai.antigem.data.pro.AntiProHarness.saveBaselineMs(baselineFile, r.totalDurationMs)
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("Quick Smoke", fontSize = 11.sp, maxLines = 1) }
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = {
                                            val r = ai.antigem.data.pro.AntiProHarness.run("full")
                                            harnessSummary = r.summaryLine(lastBaselineMs)
                                            lastBaselineMs = r.totalDurationMs
                                            ai.antigem.data.pro.AntiProHarness.saveBaselineMs(baselineFile, r.totalDurationMs)
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("Full Bench", fontSize = 11.sp, maxLines = 1) }
                                    TextButton(
                                        onClick = {
                                            val json = ai.antigem.data.pro.AntiProHarness.lastReport?.toJsonString()
                                                ?: ai.antigem.data.pro.AntiProHarness.run("quick").toJsonString()
                                            harnessClip.setText(androidx.compose.ui.text.AnnotatedString(json))
                                            Toast.makeText(context, "Harness JSON copied", Toast.LENGTH_SHORT).show()
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("JSON", fontSize = 11.sp, maxLines = 1) }
                                }
                            }
                        }
                    }

                    item {
                        var activeMode by remember { mutableStateOf(ai.antigem.data.pro.SecurityGatekeeper.permissionMode) }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(Icons.Outlined.Security, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                    Text(
                                        "Permission Mode & CaMeL Firewall",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Text(
                                    "Untrusted web/notification text cannot invoke privileged tools. Loopback Host/Origin CSRF guard active.",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ai.antigem.data.pro.TaintFirewall.PermissionMode.entries.forEach { mode ->
                                        androidx.compose.material3.FilterChip(
                                            selected = activeMode == mode,
                                            onClick = {
                                                activeMode = mode
                                                ai.antigem.data.pro.SecurityGatekeeper.permissionMode = mode
                                                Toast.makeText(context, "Permission: ${mode.label}", Toast.LENGTH_SHORT).show()
                                            },
                                            label = { Text(mode.label, fontSize = 11.sp, maxLines = 1) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item {
                        ai.antigem.ui.guard.AntiproGuardCard()
                        ai.antigem.ui.components.PermissionChecklistCard()
                    }

                    item {
                        ai.antigem.ui.guard.LocalLlmDownloaderCard()
                    }

                    item {
                        val obsClip = androidx.compose.ui.platform.LocalClipboardManager.current
                        val homeDir = remember { ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context) }
                        var refreshTick by remember { mutableIntStateOf(0) }
                        val factsCount = remember(refreshTick) { ai.antigem.data.pro.TemporalMemoryGraph.activeFacts().size }
                        val readyTasks = remember(refreshTick) { ai.antigem.data.pro.TaskDagStore.ready().size }
                        val totalTasks = remember(refreshTick) { ai.antigem.data.pro.TaskDagStore.listAll().size }
                        val macrosCount = remember(refreshTick) { ai.antigem.data.pro.MacroReplayStore.list().size }
                        val traceSum = remember(refreshTick) { ai.antigem.data.pro.AgentTraceStore.summarize() }
                        val llmSpec = remember(refreshTick) { ai.antigem.data.pro.LocalLlmRuntimeAdapter.inspect(homeDir).recommendedModel }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Agent Intelligence & Observability",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    "Facts: $factsCount · Tasks: $readyTasks/$totalTasks ready · Macros: $macrosCount",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val llmInstalled = remember(refreshTick) {
                                    ai.antigem.data.pro.LocalLlmRuntimeAdapter.isModelInstalled(homeDir, llmSpec)
                                }
                                val traceHealth = if (traceSum.errorCount == 0) "OK" else "${traceSum.errorCount} err"
                                Text(
                                    "Traces: ${traceSum.count} [$traceHealth] · p50=${traceSum.p50TotalMs}ms · p95=${traceSum.p95TotalMs}ms",
                                    fontSize = 11.sp,
                                    color = if (traceSum.errorCount == 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                                )
                                Text(
                                    "Offline LLM: ${llmSpec.displayName} (~${llmSpec.approxSizeMb} MB · ${if (llmInstalled) "Installed" else "On-demand"})",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = { refreshTick++ },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("Refresh", fontSize = 11.sp, maxLines = 1) }
                                    TextButton(
                                        onClick = {
                                            val otlp = ai.antigem.data.pro.AgentTraceStore.exportOtlpJson(50)
                                            obsClip.setText(androidx.compose.ui.text.AnnotatedString(otlp))
                                            Toast.makeText(context, "OTLP JSON copied", Toast.LENGTH_SHORT).show()
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("OTLP JSON", fontSize = 11.sp, maxLines = 1) }
                                }
                            }
                        }
                    }

                    item {
                        val previewSnap by ai.antigem.data.pro.DesktopPreviewState.state.collectAsState()
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Desktop Mini Preview (Termux:X11 · ${previewSnap.display})",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    if (previewSnap.active) "Active · ${previewSnap.lastAction} · ${previewSnap.elementCount} AT-SPI2 nodes"
                                    else "CLI mode default · Opens automatically on GUI tasks",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = { ai.antigem.data.pro.DesktopPreviewState.setVisible(!previewSnap.visible) },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text(if (previewSnap.visible) "Hide Mini" else "Show Mini", fontSize = 11.sp, maxLines = 1) }
                                    Button(
                                        onClick = { runCatching { ai.antigem.data.x11.X11DesktopManager.open(context) } },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                                    ) { Text("Open X11", fontSize = 11.sp, maxLines = 1) }
                                }
                            }
                        }
                    }

                    item {
                        var benchText by remember { mutableStateOf<String?>(null) }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Outlined.Speed, null, Modifier.size(22.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        val tokenSnap by TokenSavingsTracker.snapshot.collectAsState()
                                        Text("Token Savings Meter", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                        Text(
                                            "~${tokenSnap.estimatedSavedTokens} saved · ${tokenSnap.avoidancePercent}% no-screenshot (diffs=${tokenSnap.diffReads}, compact=${tokenSnap.compactReads}, macros=${tokenSnap.macroRuns})",
                                            fontSize = 12.sp
                                        )
                                    }
                                    TextButton(onClick = {
                                        scope.launch(kotlinx.coroutines.Dispatchers.Default) {
                                            val summary = ai.antigem.data.pro.AntiproBenchmark.run(100).formatSummary()
                                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                benchText = summary
                                            }
                                        }
                                    }) { Text("Speed Test", fontSize = 11.sp) }
                                }
                                benchText?.let {
                                    Spacer(Modifier.height(6.dp))
                                    Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSecondaryContainer)
                                }
                            }
                        }
                    }

                    item {
                        Text("One-Tap Profiles", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SettingsProfiles.builtIn.forEach { profile ->
                                FilledTonalButton(
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            val msg = JarvisMcp.applyProfileFromUi(context, profile.id)
                                                .getOrElse { it.message ?: "Failed" }
                                            auditRefresh++
                                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                ) {
                                    Text(profile.name.substringBefore(" "), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp)
                                }
                            }
                        }
                    }

                    item {
                        val hindiMode by ai.antigem.data.pro.ProHindiLabels.hindi.collectAsState()
                        val crmLeads by ai.antigem.data.pro.PropertyCrmStore.leads.collectAsState()
                        val improveList by ai.antigem.data.pro.SelfImproveQueue.suggestions.collectAsState()
                        val pendingItems = improveList.filter { it.status == ai.antigem.data.pro.SelfImproveQueue.Status.PENDING }
                        val pendingImp = pendingItems.size
                        val briefing by ai.antigem.data.pro.DailyBriefingManager.lastBriefing.collectAsState()
                        var showCrmForm by remember { mutableStateOf(false) }
                        var leadName by remember { mutableStateOf("") }
                        var leadProp by remember { mutableStateOf("") }
                        var leadLakhs by remember { mutableStateOf("") }

                        Card(shape = RoundedCornerShape(12.dp)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        ai.antigem.data.pro.ProHindiLabels.proSuiteTitle(),
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = { ai.antigem.data.pro.ProHindiLabels.setHindi(context, !hindiMode) }) {
                                        Text(if (hindiMode) "EN" else "हिंदी", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text(
                                    "${ai.antigem.data.pro.PropertyCrmStore.summaryLine()} · Self-Improve pending: $pendingImp",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            val text = ai.antigem.data.pro.DailyBriefingManager.generateText()
                                            Toast.makeText(context, text.take(180), Toast.LENGTH_LONG).show()
                                        }
                                    ) {
                                        Text(ai.antigem.data.pro.ProHindiLabels.dailyBriefing(), fontSize = 11.sp, maxLines = 1)
                                    }
                                    FilledTonalButton(
                                        modifier = Modifier.weight(1f),
                                        onClick = { showCrmForm = !showCrmForm }
                                    ) {
                                        Text(if (showCrmForm) "Hide CRM" else "+ CRM Lead", fontSize = 11.sp, maxLines = 1)
                                    }
                                }
                                if (showCrmForm) {
                                    OutlinedTextField(
                                        value = leadName,
                                        onValueChange = { leadName = it },
                                        label = { Text("Lead name", fontSize = 11.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedTextField(
                                            value = leadProp,
                                            onValueChange = { leadProp = it },
                                            label = { Text("Property", fontSize = 11.sp) },
                                            singleLine = true,
                                            modifier = Modifier.weight(1.4f)
                                        )
                                        OutlinedTextField(
                                            value = leadLakhs,
                                            onValueChange = { leadLakhs = it },
                                            label = { Text("₹ Lakhs", fontSize = 11.sp) },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    FilledTonalButton(
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            val inr = ((leadLakhs.trim().toDoubleOrNull() ?: 0.0) * 100_000.0).toLong()
                                            ai.antigem.data.pro.PropertyCrmStore.add(leadName, "", leadProp, inr)
                                            leadName = ""; leadProp = ""; leadLakhs = ""; showCrmForm = false
                                            Toast.makeText(context, "Lead saved offline", Toast.LENGTH_SHORT).show()
                                        }
                                    ) { Text("Save Lead", fontSize = 11.sp) }
                                }
                                crmLeads.take(3).forEach { l ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            ai.antigem.data.pro.PropertyCrmStore.cycleStatus(l.id)
                                        }.padding(vertical = 2.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "${l.name} · ${l.property} (${ai.antigem.data.pro.PropertyCrmStore.formatInr(l.budgetInr)})",
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(l.status.name, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                        TextButton(onClick = { ai.antigem.data.pro.PropertyCrmStore.delete(l.id) }) {
                                            Text("×", fontSize = 12.sp)
                                        }
                                    }
                                }
                                pendingItems.take(2).forEach { imp ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            "[${imp.level.name}] ${imp.title}",
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        TextButton(onClick = { ai.antigem.data.pro.SelfImproveQueue.approve(imp.id) }) {
                                            Text("Approve", fontSize = 10.sp)
                                        }
                                        TextButton(onClick = { ai.antigem.data.pro.SelfImproveQueue.reject(imp.id) }) {
                                            Text("Reject", fontSize = 10.sp)
                                        }
                                    }
                                }
                                if (briefing.isNotBlank()) {
                                    Text(briefing, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }

                    item {
                        Text("GitHub Self-Backup & Restore (~/antipro-state)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                                        val res = ai.antigem.data.pro.GitHubConfigSync.exportBundle(home)
                                        val gitOut = ai.antigem.data.pro.GitHubConfigSync.gitSync(home, push = true)
                                        Toast.makeText(context, "${res.message}\n$gitOut".take(160), Toast.LENGTH_LONG).show()
                                    }
                                }
                            ) {
                                Text("Backup Now", maxLines = 1, fontSize = 12.sp)
                            }
                            FilledTonalButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                                        ai.antigem.data.pro.GitHubConfigSync.gitSync(home, push = false)
                                        val res = ai.antigem.data.pro.GitHubConfigSync.restoreBundle(context, home)
                                        Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                                    }
                                }
                            ) {
                                Text("Restore Setup", maxLines = 1, fontSize = 12.sp)
                            }
                        }
                    }

                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Security, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Security Grants (${grants.size})", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            if (grants.isNotEmpty()) {
                                TextButton(onClick = { SettingsApprovalStore.revokeAll(context) }) {
                                    Text("Revoke All", fontSize = 11.sp)
                                }
                            }
                        }
                        if (grants.isEmpty()) {
                            Text("No active one-time approvals.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    items(grants, key = { it.key }) { g ->
                        Card(shape = RoundedCornerShape(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("${g.key} = ${g.value} (${g.scope})", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    if (g.reason.isNotBlank()) Text(g.reason, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { SettingsApprovalStore.revoke(context, g.key) }) { Text("Revoke", fontSize = 11.sp) }
                            }
                        }
                    }

                    item {
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Settings Audit Log (${auditEntries.size})", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            TextButton(onClick = {
                                scope.launch {
                                    val msg = JarvisMcp.rollbackLastSettingsFromUi(context)
                                        .getOrElse { it.message ?: "Nothing to undo" }
                                    auditRefresh++
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            }) {
                                Icon(Icons.Outlined.Restore, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Undo Last", fontSize = 12.sp)
                            }
                        }
                    }

                    items(
                        count = auditEntries.size,
                        key = { idx -> "${idx}:${auditEntries[idx].ts}:${auditEntries[idx].key}" },
                        contentType = { "audit_entry" }
                    ) { idx ->
                        val e = auditEntries[idx]
                        Text(
                            "• ${e.key}: ${e.oldValue ?: "null"} → ${e.newValue ?: "null"} (${e.source})",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                3 -> {
                    ControlHubToolsTab(
                        hindiOn = hindiOn,
                        scope = scope,
                        onUsePreset = { preset ->
                            pendingPreset = preset
                            selectedTab = 0
                            Toast.makeText(context, "Loaded ${preset.name} — paste API key & Save", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }
    }
}

private fun AgentKind.displayName(): String = when (this) {
    AgentKind.AGY -> "Antigravity"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.CLAUDE -> "Claude Code"
    AgentKind.CODEX -> "Codex"
    AgentKind.DSH -> "DeepSeek"
    AgentKind.LOCAL -> "Local"
}
