package ai.antigem.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.jarvis.JarvisVoice
import ai.antigem.data.pro.HardwareControlStore
import ai.antigem.data.pro.TinyAsrJni

/**
 * Dedicated 120 Hz-friendly Jarvis HUD sheet with a GPU Canvas reactive orb/arc,
 * live voice state, one-tap voice pipeline presets, and real-time hardware telemetry.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JarvisHudSheet(onDismiss: () -> Unit) {
    val speaking by JarvisVoice.speaking.collectAsState()
    val level by JarvisVoice.level.collectAsState()
    val lastSpoken by JarvisVoice.lastSpoken.collectAsState()
    val hw by HardwareControlStore.config.collectAsState()
    val decodeMs by TinyAsrJni.lastDecodeMs.collectAsState()

    val infinite = rememberInfiniteTransition(label = "jarvis_hud_spin")
    val sweepAngle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (speaking) 1800 else 5200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "jarvis_arc_angle"
    )

    val primary = MaterialTheme.colorScheme.primary
    val accent = MaterialTheme.colorScheme.tertiary
    val chipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
    )

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "JARVIS HUD",
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
                TextButton(onClick = onDismiss) { Text("Close") }
            }

            Box(
                modifier = Modifier.size(164.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(164.dp)) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val baseRadius = size.minDimension * 0.36f
                    val pulse = if (speaking) level.coerceIn(0f, 1f) * 18f else 4f
                    drawCircle(
                        color = primary.copy(alpha = if (speaking) 0.24f else 0.12f),
                        radius = baseRadius + pulse + 14f,
                        center = center
                    )
                    drawArc(
                        color = primary,
                        startAngle = sweepAngle,
                        sweepAngle = 110f,
                        useCenter = false,
                        style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
                    )
                    drawArc(
                        color = accent,
                        startAngle = -sweepAngle * 0.8f,
                        sweepAngle = 75f,
                        useCenter = false,
                        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                    )
                    drawCircle(
                        color = if (speaking) primary else accent.copy(alpha = 0.7f),
                        radius = baseRadius * (0.68f + (if (speaking) level * 0.16f else 0f)),
                        center = center
                    )
                }
                Text(
                    if (speaking) "SPEAKING" else "READY",
                    color = MaterialTheme.colorScheme.onPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            if (lastSpoken.isNotBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        lastSpoken.take(180),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                        maxLines = 3
                    )
                }
            }

            Text(
                "Gain ${"%.2f".format(hw.micGain)}x · Floor ${"%.4f".format(HardwareControlStore.ambientNoiseFloor())} · " +
                    "Decode ${if (decodeMs > 0) "${decodeMs}ms" else "—"} · ${hw.perfProfile.label}",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                HardwareControlStore.VoicePipelinePreset.entries.forEach { preset ->
                    FilterChip(
                        selected = hw.voicePreset == preset,
                        onClick = { HardwareControlStore.applyVoicePreset(preset, fromAgent = false) },
                        label = { Text(preset.label, fontSize = 10.sp, maxLines = 1) },
                        colors = chipColors,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { JarvisVoice.stop() },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) { Text("Stop Speech", fontSize = 12.sp) }
                OutlinedButton(
                    onClick = { HardwareControlStore.autoCalibrate(fromAgent = false) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) { Text("Auto-Calibrate", fontSize = 12.sp) }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}
