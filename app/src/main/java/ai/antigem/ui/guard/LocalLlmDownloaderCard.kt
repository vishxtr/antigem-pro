package ai.antigem.ui.guard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.pro.LocalLlmRuntimeAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Isolated Control Hub UI for inspecting, downloading (resumable HTTPS + SHA-256), and deleting
 * on-demand local AI models (`Qwen 2.5`, `Gemma 2/4`, `EmbeddingGemma 2`) under `~/.agents/models/`.
 */
@Composable
fun LocalLlmDownloaderCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val homeDir = remember { LocalEnvironmentManager.getHomeDir(context) }
    var tick by remember { mutableIntStateOf(0) }
    var selectedId by remember { mutableStateOf(LocalLlmRuntimeAdapter.CATALOG.first().id) }
    var urlText by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }

    val models = remember(tick) { LocalLlmRuntimeAdapter.CATALOG }
    val selected = models.firstOrNull { it.id == selectedId } ?: models.first()
    val installed = remember(tick, selected.id) { LocalLlmRuntimeAdapter.isModelInstalled(homeDir, selected) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF15181E))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Offline AI Model Manager (~/.agents/models/)",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            models.forEach { spec ->
                val isInst = remember(tick, spec.id) { LocalLlmRuntimeAdapter.isModelInstalled(homeDir, spec) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${if (spec.id == selected.id) "● " else "○ "}${spec.displayName} (~${spec.approxSizeMb} MB)",
                        color = if (spec.id == selected.id) Color(0xFF60A5FA) else Color(0xFFCBD5E1),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = { selectedId = spec.id },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(if (isInst) "Installed" else "Select", fontSize = 10.sp)
                    }
                }
            }

            OutlinedTextField(
                value = urlText,
                onValueChange = { urlText = it },
                label = { Text("HTTPS model URL for ${selected.id}", fontSize = 10.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (busy) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            statusText?.let { msg ->
                Text(msg, color = Color(0xFF94A3B8), fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val url = urlText.trim()
                        if (!url.startsWith("https://")) {
                            statusText = "Enter a valid https:// model URL."
                            return@Button
                        }
                        busy = true
                        progress = 0f
                        statusText = "Downloading ${selected.fileName}…"
                        scope.launch(Dispatchers.IO) {
                            val res = LocalLlmRuntimeAdapter.downloadModelWithResume(
                                homeDir = homeDir,
                                spec = selected,
                                downloadUrl = url
                            ) { done, total ->
                                if (total > 0L) progress = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            }
                            withContext(Dispatchers.Main) {
                                busy = false
                                statusText = res.fold(
                                    onSuccess = { "Downloaded: ${it.name}" },
                                    onFailure = { "Failed: ${it.message}" }
                                )
                                tick++
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) { Text(if (installed) "Verify / Redownload" else "Download", fontSize = 11.sp) }

                if (installed) {
                    OutlinedButton(
                        onClick = {
                            File(LocalLlmRuntimeAdapter.modelsDir(homeDir), selected.fileName).delete()
                            statusText = "Deleted ${selected.fileName}"
                            tick++
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) { Text("Delete", fontSize = 11.sp, color = Color(0xFFEF4444)) }
                }
            }
        }
    }
}
