package ai.antigem.ui.components

import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.StickyNote2
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import ai.antigem.data.automation.TokenSavingsTracker
import ai.antigem.data.jarvis.JarvisMcp
import ai.antigem.data.pro.SettingsProfiles
import ai.antigem.data.teams.JarvisTeams
import ai.antigem.data.teams.TeamCore
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App-lived coroutine scope for bottom-sheet actions (handoff, profiles, skill sync).
 * Prevents `LeftCompositionCancellationException` when a sheet dismisses immediately after tap.
 */
internal val proActionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * AntiGem Pro quick command palette connecting CommandPaletteSheet to real one-tap actions:
 * Unified Control Hub, mid-task cross-agent handoff, shared memory/rules, token savings,
 * profiles, universal shared-skills sync, Teams controls, and fast navigation.
 */
@Composable
fun ProCommandPaletteHost(
    activeChatId: String?,
    activeAgent: AgentKind?,
    onDismiss: () -> Unit,
    onOpenIde: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenNotes: (() -> Unit)?,
    onOpenFiles: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    onOpenJarvisSettings: () -> Unit,
    onOpenThemes: () -> Unit
) {
    val context = LocalContext.current
    val appCtx = remember(context) { context.applicationContext }
    val teamsPaused = TeamCore.company.value.paused
    var showHub by remember { mutableStateOf(false) }
    var hubTab by remember { mutableIntStateOf(0) }

    if (showHub) {
        ControlHubSheet(
            activeChatId = activeChatId,
            activeAgent = activeAgent,
            initialTab = hubTab,
            onDismiss = {
                showHub = false
                onDismiss()
            }
        )
        return
    }

    val actions = remember(activeChatId, activeAgent, teamsPaused) {
        buildList {
            add(
                CommandPaletteAction(
                    id = "open_control_hub_agents",
                    label = "Open Control Hub",
                    category = "Hub",
                    hint = "Agents, fallback order & Swarm board",
                    icon = Icons.Outlined.Dashboard,
                    keepOpen = true
                ) {
                    hubTab = 0
                    showHub = true
                }
            )
            add(
                CommandPaletteAction(
                    id = "open_control_hub_memory",
                    label = "Shared Memory & Rules",
                    category = "Hub",
                    hint = "Shared across all 5 coding agents",
                    icon = Icons.Outlined.Memory,
                    keepOpen = true
                ) {
                    hubTab = 1
                    showHub = true
                }
            )
            add(
                CommandPaletteAction(
                    id = "open_control_hub_safety",
                    label = "Savings, Profiles & Safety",
                    category = "Hub",
                    hint = TokenSavingsTracker.summaryText(),
                    icon = Icons.Outlined.Speed,
                    keepOpen = true
                ) {
                    hubTab = 2
                    showHub = true
                }
            )
            add(
                CommandPaletteAction(
                    id = "open_control_hub_tools",
                    label = "Tools: TinyASR, NeuTTS & uv",
                    category = "Hub",
                    hint = "Offline STT/TTS, CodeGraph, models & MCP",
                    icon = Icons.Outlined.Tune,
                    keepOpen = true
                ) {
                    hubTab = 3
                    showHub = true
                }
            )

            if (!activeChatId.isNullOrBlank()) {
                val targets = listOf(
                    AgentKind.OPENCODE to "OpenCode",
                    AgentKind.AGY to "AGY",
                    AgentKind.CLAUDE to "Claude",
                    AgentKind.CODEX to "Codex",
                    AgentKind.DSH to "DSH"
                )
                targets.filter { (kind, _) -> kind != activeAgent }.forEach { (kind, label) ->
                    add(
                        CommandPaletteAction(
                            id = "handoff_${kind.name.lowercase()}",
                            label = "Switch → $label",
                            category = "Handoff",
                            hint = "Keep session, memory & RULES.md",
                            icon = Icons.Outlined.SwapHoriz
                        ) {
                            Toast.makeText(appCtx, "Switching to $label…", Toast.LENGTH_SHORT).show()
                            proActionScope.launch {
                                val msg = JarvisMcp.handoffFromUi(activeChatId, kind)
                                    .getOrElse { it.message ?: "Handoff failed" }
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    )
                }
            }

            SettingsProfiles.builtIn.forEach { profile ->
                add(
                    CommandPaletteAction(
                        id = "profile_${profile.id}",
                        label = "Profile: ${profile.name}",
                        category = "Profiles",
                        hint = profile.description,
                        icon = Icons.Outlined.Tune
                    ) {
                        proActionScope.launch {
                            val msg = JarvisMcp.applyProfileFromUi(appCtx, profile.id)
                                .getOrElse { it.message ?: "Profile failed" }
                            withContext(Dispatchers.Main) {
                                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                )
            }

            add(
                CommandPaletteAction(
                    id = "sync_shared_skills",
                    label = "Sync skills (all 5 agents)",
                    category = "Skills",
                    hint = "~/.agents/skills ↔ all CLIs",
                    icon = Icons.Outlined.Sync
                ) {
                    proActionScope.launch {
                        val msg = JarvisMcp.syncSharedSkillsFromUi(appCtx)
                            .getOrElse { it.message ?: "Skill sync failed" }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )

            add(
                CommandPaletteAction(
                    id = "teams_deploy_omega_squad",
                    label = "Deploy Omega Squad (6 agents)",
                    category = "Teams",
                    hint = "Aria, Dex, Nova, Vance, Echo & Sage",
                    icon = Icons.Outlined.Groups
                ) {
                    proActionScope.launch {
                        val msg = JarvisTeams.applyBlueprint(appCtx)
                            .getOrElse { it.message ?: "Blueprint failed" }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            )

            add(
                CommandPaletteAction(
                    id = "teams_toggle_pause",
                    label = if (teamsPaused) "Resume all Teams" else "Pause all Teams",
                    category = "Teams",
                    hint = if (teamsPaused) "Restart autonomous turns" else "Hold all team work",
                    icon = if (teamsPaused) Icons.Outlined.PlayCircle else Icons.Outlined.PauseCircle
                ) {
                    proActionScope.launch {
                        val msg = JarvisTeams.setPaused(!teamsPaused)
                            .getOrElse { it.message ?: "Teams not ready" }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )

            add(CommandPaletteAction("nav_ide", "Open IDE / Code Editor", "Jump", "", Icons.Outlined.Code, onRun = onOpenIde))
            add(CommandPaletteAction("nav_terminal", "Open Linux Terminal", "Jump", "", Icons.Outlined.Terminal, onRun = onOpenTerminal))
            add(CommandPaletteAction("nav_browser", "Open Built-in Browser", "Jump", "", Icons.Outlined.Language, onRun = onOpenBrowser))
            onOpenNotes?.let { add(CommandPaletteAction("nav_notes", "Open Notes", "Jump", "", Icons.Outlined.StickyNote2, onRun = it)) }
            onOpenFiles?.let { add(CommandPaletteAction("nav_files", "Open Files", "Jump", "", Icons.Outlined.Folder, onRun = it)) }
            add(CommandPaletteAction("nav_themes", "Themes & Appearance", "Customize", "", Icons.Outlined.Palette, onRun = onOpenThemes))
            add(CommandPaletteAction("nav_jarvis", "Jarvis Voice & Control Settings", "Settings", "", Icons.Outlined.Tune, onRun = onOpenJarvisSettings))
            add(
                CommandPaletteAction(
                    id = "undo_last_setting",
                    label = "Undo last setting change",
                    category = "Settings",
                    hint = "Roll back from Jarvis audit log",
                    icon = Icons.Outlined.Restore
                ) {
                    proActionScope.launch {
                        val msg = JarvisMcp.rollbackLastSettingsFromUi(appCtx)
                            .getOrElse { it.message ?: "Nothing to undo" }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )
            add(CommandPaletteAction("nav_teams_info", "Teams Status Summary", "Teams", "Show active members & tasks", Icons.Outlined.Groups) {
                proActionScope.launch {
                    val summary = JarvisTeams.overview().lineSequence().take(3).joinToString(" · ")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appCtx, summary, Toast.LENGTH_LONG).show()
                    }
                }
            })
            add(CommandPaletteAction("nav_settings", "All Settings", "Settings", "", Icons.Outlined.Settings, onRun = onOpenSettings))
        }
    }

    CommandPaletteSheet(
        actions = actions,
        onDismiss = onDismiss,
        placeholder = "Search Hub, agents, memory…"
    )
}
