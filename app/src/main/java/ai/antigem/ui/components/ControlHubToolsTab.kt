package ai.antigem.ui.components

import ai.antigem.data.audio.ChatReadAloud
import ai.antigem.data.audio.speech.NeuTtsEngine
import ai.antigem.data.audio.speech.VoiceProfiles
import ai.antigem.data.audio.speech.VoiceProvider
import ai.antigem.data.jarvis.JarvisPreferences
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.pro.BloodBrowserMcpHelper
import ai.antigem.data.pro.BloodshotHelper
import ai.antigem.data.pro.LocalModelRegistry
import ai.antigem.data.pro.OptionalAssetDownloader
import ai.antigem.data.pro.ProviderVaultPresets
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Modular Tools tab extracted from ControlHubSheet:
 * - TTS Engine quick switcher (Default Android ↔ NeuTTS Mini 1 offline)
 * - Auto Setup & Verified Downloads
 * - Encrypted Hugging Face token vault (+ Test Token)
 * - Optional models & binaries with live byte progress, Cancel, and Delete
 * - Blood Browser MCP & Bloodshot Studio cards
 * - Quick Provider Presets
 */
private data class TinyToolsScan(
    val models: List<LocalModelRegistry.ModelState>,
    val blood: Boolean,
    val neu: NeuTtsEngine.Status,
    val tiny: ai.antigem.data.pro.TinyAsrEngine.Status,
    val thermal: Int
)

@Composable
internal fun ColumnScope.ControlHubToolsTab(
    hindiOn: Boolean,
    scope: CoroutineScope,
    onUsePreset: (ProviderVaultPresets.Preset) -> Unit
) {
    val context = LocalContext.current
    val toolsHome = remember { LocalEnvironmentManager.getHomeDir(context) }
    val dlStates by OptionalAssetDownloader.states.collectAsState()
    var modelRefresh by remember { mutableIntStateOf(0) }
    var hfTokenInput by remember { mutableStateOf("") }
    var hfStatus by remember { mutableStateOf(OptionalAssetDownloader.maskedHfToken(context)) }
    // Key disk re-scans only on download phase transitions (not byte/percent ticks) to avoid main-thread jank.
    val phaseKey = remember(dlStates) {
        dlStates.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value.phase.name}" }
    }
    var modelStates by remember { mutableStateOf<List<LocalModelRegistry.ModelState>>(emptyList()) }
    var bloodInstalled by remember { mutableStateOf(false) }
    var neuStatus by remember {
        mutableStateOf(
            NeuTtsEngine.Status(
                backboneReady = false,
                decoderReady = false,
                runtimeReady = false,
                dataDirReady = false,
                backboneBytes = 0L,
                decoderBytes = 0L,
                modelsDir = "",
                cliPath = "",
                recommendedThreads = 2
            )
        )
    }
    var tinyStatus by remember {
        mutableStateOf(
            ai.antigem.data.pro.TinyAsrEngine.Status(
                enReady = false,
                hiReady = false,
                lidReady = false,
                jniReady = false,
                mode = ai.antigem.data.pro.TinyAsrEngine.Mode.AUTO_FALLBACK,
                recommendedThreads = 2
            )
        )
    }
    var thermalStatus by remember { mutableIntStateOf(0) }
    val tinyMode by ai.antigem.data.pro.TinyAsrEngine.mode.collectAsState()
    androidx.compose.runtime.LaunchedEffect(modelRefresh, phaseKey, tinyMode) {
        val (models, blood, neu, tiny, therm) = withContext(Dispatchers.IO) {
            val t = ai.antigem.data.pro.ThermalGovernor.refresh(context)
            TinyToolsScan(
                models = LocalModelRegistry.inspectAll(toolsHome),
                blood = BloodBrowserMcpHelper.isBinaryInstalled(toolsHome),
                neu = NeuTtsEngine.status(toolsHome),
                tiny = ai.antigem.data.pro.TinyAsrEngine.status(toolsHome, thermalStatus = t),
                thermal = t
            )
        }
        modelStates = models
        bloodInstalled = blood
        neuStatus = neu
        tinyStatus = tiny
        thermalStatus = therm
    }
    val toolsClip = LocalClipboardManager.current
    val anyDownloading = dlStates.values.any { it.phase == OptionalAssetDownloader.Phase.DOWNLOADING }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
        modifier = Modifier.fillMaxWidth().weight(1f)
    ) {
        item {
            val jarvisVoices = remember { JarvisPreferences.savedVoices() }
            val chatVoices = remember { VoiceProfiles.chat(context) }
            val jarvisProfile = jarvisVoices?.current?.collectAsState()?.value
            val chatProfile by chatVoices.current.collectAsState()
            val jarvisIsNeu = jarvisProfile?.isNeuTts == true
            val chatIsNeu = chatProfile.isNeuTts

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (hindiOn) "TTS इंजन (आवाज़)" else "TTS Engine (Voice Output)",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            when {
                                neuStatus.isFullyReady -> "NeuTTS Ready"
                                neuStatus.weightsReady -> "Weights Ready"
                                else -> "Setup Needed"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (neuStatus.isFullyReady) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        "NeuTTS Mini 1: ${neuStatus.summary} · Auto-Hindi fallback: ON",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    val chipColors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                    )
                    if (jarvisVoices != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Jarvis:", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(72.dp))
                            FilterChip(
                                selected = !jarvisIsNeu && jarvisProfile?.provider == VoiceProvider.DEVICE,
                                onClick = { jarvisVoices.select(VoiceProvider.DEVICE) },
                                label = { Text("Default", fontSize = 11.sp, maxLines = 1, softWrap = false) },
                                colors = chipColors
                            )
                            FilterChip(
                                selected = jarvisIsNeu,
                                onClick = {
                                    jarvisVoices.select(VoiceProvider.NEUTTS)
                                    if (!neuStatus.isFullyReady) {
                                        Toast.makeText(
                                            context,
                                            "NeuTTS selected (falls back to Android until models + runtime are ready)",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                label = { Text("NeuTTS", fontSize = 11.sp, maxLines = 1, softWrap = false) },
                                colors = chipColors
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Read Aloud:", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(72.dp))
                        FilterChip(
                            selected = !chatIsNeu && chatProfile.provider == VoiceProvider.DEVICE,
                            onClick = {
                                ChatReadAloud.stop()
                                chatVoices.select(VoiceProvider.DEVICE)
                            },
                            label = { Text("Default", fontSize = 11.sp, maxLines = 1, softWrap = false) },
                            colors = chipColors
                        )
                        FilterChip(
                            selected = chatIsNeu,
                            onClick = {
                                ChatReadAloud.stop()
                                chatVoices.select(VoiceProvider.NEUTTS)
                                if (!neuStatus.isFullyReady) {
                                    Toast.makeText(
                                        context,
                                        "NeuTTS selected (download backbone + decoder below & install runtime)",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            label = { Text("NeuTTS", fontSize = 11.sp, maxLines = 1, softWrap = false) },
                            colors = chipColors
                        )
                    }
                    val activeProfile = jarvisProfile ?: chatProfile
                    val activeVoiceName = activeProfile.voice.ifBlank {
                        if (activeProfile.isNeuTts) NeuTtsEngine.DEFAULT_VOICE_ID else "system"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Active: ${activeProfile.provider.id} · $activeVoiceName",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(
                            onClick = {
                                ChatReadAloud.playSelection(context, "Hello from AntiGem Pro.")
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) { Text("Test Voice", fontSize = 11.sp) }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (hindiOn) "ऑफ़लाइन STT (TinyASR)" else "Offline STT (TinyASR)",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            when {
                                tinyStatus.isEngineUsable -> "Ready (Zero-Beep)"
                                tinyStatus.anyPackReady -> "Packs Ready"
                                else -> "Optional (30 MB)"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (tinyStatus.isEngineUsable) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        "${tinyStatus.summary} · Apache-2.0 · Use Android mode for Hinglish",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val sttChipColors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ai.antigem.data.pro.TinyAsrEngine.Mode.entries.forEach { m ->
                            val shortLabel = when (m) {
                                ai.antigem.data.pro.TinyAsrEngine.Mode.AUTO_FALLBACK -> "Auto"
                                ai.antigem.data.pro.TinyAsrEngine.Mode.TINY_EN -> "EN"
                                ai.antigem.data.pro.TinyAsrEngine.Mode.TINY_HI -> "HI"
                                ai.antigem.data.pro.TinyAsrEngine.Mode.ANDROID -> "Android"
                            }
                            FilterChip(
                                selected = tinyMode == m,
                                onClick = {
                                    ai.antigem.data.pro.TinyAsrEngine.setMode(context, m)
                                    // Keep Jarvis Speech Recognition in sync when user explicitly switches STT mode.
                                    when (m) {
                                        ai.antigem.data.pro.TinyAsrEngine.Mode.TINY_EN,
                                        ai.antigem.data.pro.TinyAsrEngine.Mode.TINY_HI ->
                                            JarvisPreferences.sttEngine.set("tinyasr")
                                        ai.antigem.data.pro.TinyAsrEngine.Mode.ANDROID ->
                                            JarvisPreferences.sttEngine.set("android")
                                        ai.antigem.data.pro.TinyAsrEngine.Mode.AUTO_FALLBACK ->
                                            JarvisPreferences.sttEngine.set("auto")
                                    }
                                    modelRefresh++
                                    Toast.makeText(context, "STT: ${m.label}", Toast.LENGTH_SHORT).show()
                                },
                                label = { Text(shortLabel, fontSize = 11.sp, maxLines = 1, softWrap = false) },
                                colors = sttChipColors
                            )
                        }
                    }
                    val jarvisSttNow by JarvisPreferences.sttEngine.state.collectAsState()
                    val lastDecodeMs by ai.antigem.data.pro.TinyAsrJni.lastDecodeMs.collectAsState()
                    val appCtx = remember(context) { context.applicationContext }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Active: ${tinyMode.label} · Jarvis STT: $jarvisSttNow",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f).padding(end = 6.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            enabled = tinyStatus.isEngineUsable,
                            onClick = {
                                proActionScope.launch {
                                    val resolved = ai.antigem.data.pro.TinyAsrEngine.resolveBackend(tinyStatus, JarvisPreferences.sttLanguage.value)
                                    val pack = ai.antigem.data.pro.TinyAsrEngine.activePackFile(toolsHome, resolved)
                                        ?: ai.antigem.data.pro.TinyAsrEngine.enPackFile(toolsHome).takeIf { it.isFile }
                                        ?: ai.antigem.data.pro.TinyAsrEngine.hiPackFile(toolsHome).takeIf { it.isFile }
                                    val ok = if (pack != null) ai.antigem.data.pro.TinyAsrJni.warmUp(pack, tinyStatus.recommendedThreads) else false
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(
                                            appCtx,
                                            if (ok) "TinyASR warmed (${ai.antigem.data.pro.TinyAsrJni.lastDecodeMs.value} ms)" else "TinyASR warm-up skipped",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        ) { Text("Warm Up", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                    }
                    Text(
                        "Last decode: ${if (lastDecodeMs > 0L) "$lastDecodeMs ms" else "not measured yet"} · " +
                            "Thermal: ${ai.antigem.data.pro.ThermalGovernor.compactLabel(thermalStatus)} · " +
                            "MCP save: ~${ai.antigem.data.pro.DeferredMcpCatalog.estimatedTokensSavedPerTurn()} tok/turn · " +
                            ai.antigem.data.pro.ResultTtlCache.shared.statsLine(),
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            val rulesNow by ai.antigem.data.pro.SharedMemoryStore.rules.collectAsState()
            val memNow by ai.antigem.data.pro.SharedMemoryStore.items.collectAsState()
            val bloat = remember(rulesNow, memNow) {
                ai.antigem.data.pro.MemoryBloatMonitor.inspect(rulesNow, memNow)
            }
            var graphStatus by remember(modelRefresh) { mutableStateOf(ai.antigem.data.pro.CodeGraphIndex.statusLine()) }
            var uvStatus by remember { mutableStateOf("uv: …") }
            androidx.compose.runtime.LaunchedEffect(modelRefresh) {
                uvStatus = withContext(Dispatchers.IO) { ai.antigem.data.pro.UvEnvHelper.statusLine(toolsHome) }
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (hindiOn) "डेव स्पीड और कॉन्टेक्स्ट" else "Dev Speed & Context",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            bloat.level.name,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = when (bloat.level) {
                                ai.antigem.data.pro.MemoryBloatMonitor.Level.BLOATED -> MaterialTheme.colorScheme.error
                                ai.antigem.data.pro.MemoryBloatMonitor.Level.GROWING -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                    Text(
                        "$graphStatus · $uvStatus",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        bloat.compactSummary,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(
                            onClick = {
                                val appCtx = context.applicationContext
                                proActionScope.launch {
                                    val status = withContext(Dispatchers.IO) {
                                        ai.antigem.data.pro.CodeGraphIndex.indexDir(toolsHome)
                                        ai.antigem.data.pro.CodeGraphIndex.statusLine()
                                    }
                                    withContext(Dispatchers.Main) {
                                        graphStatus = status
                                        Toast.makeText(appCtx, status, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("Index Code", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        TextButton(
                            onClick = {
                                toolsClip.setText(AnnotatedString(ai.antigem.data.pro.UvEnvHelper.INSTALL_CMD))
                                Toast.makeText(context, "Copied uv install command", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("Copy uv", fontSize = 11.sp) }
                        TextButton(
                            onClick = {
                                val pkt = ai.antigem.data.pro.MemoryBloatMonitor.buildRecoveryPacket(rulesNow, memNow)
                                toolsClip.setText(AnnotatedString(pkt))
                                Toast.makeText(context, "Copied compaction recovery", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("Recovery", fontSize = 11.sp) }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val readyCount = modelStates.count { it.status == LocalModelRegistry.Status.READY }
                    val totalUsedBytes = remember(modelStates) { modelStates.sumOf { it.actualBytes } }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (hindiOn) "ऑटो सेटअप और डाउनलोड" else "Auto Setup & Downloads",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "$readyCount/${modelStates.size} ready · ${OptionalAssetDownloader.formatBytesMb(totalUsedBytes)}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    Text(
                        "Downloads verified public assets (Silero VAD 2.1 MB + Blood Browser v0.1.11 12.7 MB) and auto-registers Blood MCP. Save a read-only HF token below to include NeuTTS Mini 1 (backbone 52 MB + decoder 24 MB).",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (anyDownloading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            enabled = !anyDownloading,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            onClick = {
                                scope.launch {
                                    val token = OptionalAssetDownloader.loadHfToken(context)
                                    val msg = withContext(Dispatchers.IO) {
                                        OptionalAssetDownloader.downloadAllVerified(toolsHome, token)
                                    }
                                    modelRefresh++
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        ) {
                            Text(if (anyDownloading) "Downloading…" else "Setup All", fontSize = 11.sp, maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            onClick = {
                                val guide = LocalModelRegistry.installGuideText(toolsHome)
                                toolsClip.setText(AnnotatedString(guide))
                                Toast.makeText(context, "Copied model paths", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text("Copy Paths", fontSize = 11.sp, maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            onClick = {
                                scope.launch {
                                val freed = withContext(Dispatchers.IO) {
                                    var total = 0L
                                    context.cacheDir.listFiles()?.forEach { f ->
                                        if (f.isFile && f.name.startsWith("neutts_") && f.name.endsWith(".wav")) {
                                            total += f.length()
                                            f.delete()
                                        }
                                    }
                                    java.io.File(toolsHome, ".agents/models").walkTopDown()
                                        .filter { it.isFile && it.name.endsWith(".tmp") }
                                        .forEach { f ->
                                            total += f.length()
                                            f.delete()
                                        }
                                    total
                                }
                                modelRefresh++
                                Toast.makeText(
                                    context,
                                    "Cleaned ${OptionalAssetDownloader.formatBytesMb(freed)} cache",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }) {
                            Text("Clean Cache", fontSize = 11.sp, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        item {
            Card(shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Hugging Face Token (Encrypted BYOK)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        hfStatus ?: "Not set · Needed only for gated models (NeuTTS Mini 1). Never synced.",
                        fontSize = 10.sp,
                        color = if (hfStatus != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = hfTokenInput,
                        onValueChange = { hfTokenInput = it },
                        placeholder = { Text("hf_... (read-only token)", fontSize = 11.sp) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = hfTokenInput.trim().isNotEmpty(),
                            onClick = {
                                OptionalAssetDownloader.saveHfToken(context, hfTokenInput)
                                hfTokenInput = ""
                                hfStatus = OptionalAssetDownloader.maskedHfToken(context)
                                Toast.makeText(context, "HF token saved encrypted on device", Toast.LENGTH_SHORT).show()
                            }
                        ) { Text("Save Token", fontSize = 11.sp) }
                        if (hfStatus != null || hfTokenInput.trim().isNotEmpty()) {
                            TextButton(onClick = {
                                scope.launch {
                                    val candidate = hfTokenInput.trim().ifEmpty {
                                        OptionalAssetDownloader.loadHfToken(context).orEmpty()
                                    }
                                    val (_, msg) = withContext(Dispatchers.IO) {
                                        OptionalAssetDownloader.testHfToken(candidate)
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }) { Text("Test Token", fontSize = 11.sp) }
                        }
                        if (hfStatus != null) {
                            TextButton(onClick = {
                                OptionalAssetDownloader.clearHfToken(context)
                                hfStatus = null
                                Toast.makeText(context, "HF token removed", Toast.LENGTH_SHORT).show()
                            }) { Text("Clear", fontSize = 11.sp) }
                        }
                    }
                }
            }
        }

        item {
            val threads = LocalModelRegistry.recommendedMobileThreads(Runtime.getRuntime().availableProcessors())
            Text(
                "Models & Binaries (CPU cap: $threads thr · Moto G54 / 120 Hz tuned)",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        items(modelStates, key = { it.spec.id }) { m ->
            val dl = dlStates[m.spec.id]
            val isBusy = dl != null && dl.phase == OptionalAssetDownloader.Phase.DOWNLOADING
            val statusText = when {
                isBusy -> "DL ${dl.percent}%"
                dl != null && dl.phase == OptionalAssetDownloader.Phase.FAILED -> "FAILED"
                else -> m.status.name
            }
            Card(shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            val sizeLabel = if (m.actualBytes > 0L) {
                                OptionalAssetDownloader.formatBytesMb(m.actualBytes)
                            } else "~${m.spec.approxSizeMb} MB"
                            Text("${m.spec.label} ($sizeLabel)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text(m.spec.note, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (dl != null && dl.message.isNotBlank() && dl.phase != OptionalAssetDownloader.Phase.IDLE) {
                                Text(dl.message, fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                statusText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (m.status == LocalModelRegistry.Status.READY)
                                    MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (isBusy) {
                                TextButton(
                                    onClick = { OptionalAssetDownloader.cancel(m.spec.id) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) { Text("Cancel", fontSize = 10.sp, color = MaterialTheme.colorScheme.error) }
                            } else if (m.status == LocalModelRegistry.Status.READY) {
                                TextButton(
                                    onClick = {
                                        val removed = OptionalAssetDownloader.deleteAsset(toolsHome, m.spec)
                                        modelRefresh++
                                        Toast.makeText(
                                            context,
                                            if (removed) "Removed ${m.spec.label}" else "Could not remove ${m.spec.label}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) { Text("Delete", fontSize = 10.sp, color = MaterialTheme.colorScheme.error) }
                            } else if (m.spec.downloadUrl != null) {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            val token = if (m.spec.isGated) {
                                                OptionalAssetDownloader.loadHfToken(context)
                                            } else null
                                            val (_, msg) = withContext(Dispatchers.IO) {
                                                OptionalAssetDownloader.downloadOne(toolsHome, m.spec, token)
                                            }
                                            modelRefresh++
                                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) { Text("Download", fontSize = 10.sp) }
                            } else {
                                Text(
                                    if (m.spec.isGated) "Gated" else "Manual",
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    if (isBusy) {
                        Spacer(Modifier.height(6.dp))
                        val pct = dl.percent.coerceIn(0, 100)
                        if (pct > 0) {
                            LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }

        item {
            Card(shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Blood Browser MCP (Public Docs Only)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        BloodBrowserMcpHelper.statusLine(toolsHome) +
                            " · Banking, logins, LAN & localhost blocked.",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            val ok = BloodBrowserMcpHelper.ensureDefaultMcpConfig(toolsHome)
                            modelRefresh++
                            val msg = if (ok) "Registered blood-browser.json" else "Install Blood Browser first (Setup All)"
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }) {
                            Text(if (bloodInstalled) "Re-register MCP" else "Register MCP", fontSize = 11.sp)
                        }
                        TextButton(onClick = {
                            val binPath = BloodBrowserMcpHelper.defaultBinaryFile(toolsHome).absolutePath
                            val json = BloodBrowserMcpHelper.buildMcpConfigJson(binPath)
                            toolsClip.setText(AnnotatedString(json))
                            Toast.makeText(context, "Copied Blood MCP JSON", Toast.LENGTH_SHORT).show()
                        }) {
                            Text("Copy MCP JSON", fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        item {
            Card(shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Zero-Key Web Search MCP (OpenCode / All Agents)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Local stdio bridge → DuckDuckGo HTML + Lite fallback via Unix IPC (bypasses flaky remote search endpoints).",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = {
                        val scriptPath = ai.antigem.data.pro.WebSearchMcpHelper.defaultScriptFile(toolsHome).absolutePath
                        val json = ai.antigem.data.pro.WebSearchMcpHelper.buildMcpConfigJson(scriptPath)
                        toolsClip.setText(AnnotatedString(json))
                        Toast.makeText(context, "Copied Web Search MCP JSON", Toast.LENGTH_SHORT).show()
                    }) {
                        Text("Copy Web Search MCP", fontSize = 11.sp)
                    }
                }
            }
        }

        item {
            Card(shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Bloodshot Studio (${BloodshotHelper.VERSION})", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        BloodshotHelper.statusLine(toolsHome) +
                            " · Draft .blood scenes here and render on PC/x64 or macOS arm64.",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            toolsClip.setText(AnnotatedString(BloodshotHelper.LINUX_X64_INSTALL_CMD))
                            Toast.makeText(context, "Copied Linux x64 install command", Toast.LENGTH_SHORT).show()
                        }) {
                            Text("Copy x64 Install", fontSize = 11.sp)
                        }
                        TextButton(onClick = {
                            toolsClip.setText(AnnotatedString(BloodshotHelper.starterBeatTitleTemplate()))
                            Toast.makeText(context, "Copied starter .blood template", Toast.LENGTH_SHORT).show()
                        }) {
                            Text("Copy .blood", fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        item {
            Text(
                "Quick Provider Presets (1-tap fills + Provider)",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        items(ProviderVaultPresets.ALL, key = { it.id }) { preset ->
            Card(shape = RoundedCornerShape(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(preset.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("${preset.purpose} · ${preset.model}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { onUsePreset(preset) }) {
                        Text("Use", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
