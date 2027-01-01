package ai.antigem.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberCoroutineScope
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.pro.DesktopPreviewMath
import ai.antigem.data.pro.DesktopPreviewState
import ai.antigem.data.x11.X11DesktopManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Draggable, low-overhead floating mini live preview window for Termux:X11 (`DISPLAY=:0`).
 *
 * Updates whenever `antipro-desktop` executes `desktop_start`, `desktop_launch`, `desktop_click`,
 * `desktop_type`, `desktop_key`, or `desktop_screenshot`, AND polls loopback `scrot` every 2.5s
 * while active & live so starting X11 directly from Settings also displays live frames.
 * Uses `ContentScale.Fit` + [DesktopPreviewMath.mapFitTapToX11] so tap-to-click never drifts.
 */
@Composable
fun DesktopMiniPreviewOverlay(modifier: Modifier = Modifier) {
    val snap by DesktopPreviewState.state.collectAsState()
    if (!snap.visible) return

    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var offsetX by remember { mutableStateOf(0f) }
    var offsetY by remember { mutableStateOf(0f) }
    var expanded by remember { mutableStateOf(false) }
    var lastTapLabel by remember { mutableStateOf<String?>(null) }
    var frameBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var srcWidth by remember { mutableStateOf(0) }
    var srcHeight by remember { mutableStateOf(0) }

    fun decodeWithRealBounds(path: String): Triple<Bitmap, Int, Int>? {
        val f = File(path)
        if (!f.isFile || f.length() < 128L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        val realW = bounds.outWidth
        val realH = bounds.outHeight
        if (realW <= 0 || realH <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = DesktopPreviewMath.computeInSampleSize(realW, realH, maxDim = 960)
        }
        val bmp = BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
        return Triple(bmp, realW, realH)
    }

    // Idle auto-pause after 3 minutes without frame updates to save battery.
    LaunchedEffect(snap.updatedAtMs, snap.liveEnabled, snap.active) {
        if (!snap.liveEnabled || !snap.active) return@LaunchedEffect
        delay(3 * 60 * 1000L)
        if (DesktopPreviewState.state.value.liveEnabled) {
            DesktopPreviewState.toggleLive()
        }
    }

    // Decode pushed frames whenever antipro-desktop updates lastFramePath.
    LaunchedEffect(snap.lastFramePath, snap.updatedAtMs, snap.liveEnabled) {
        if (!snap.liveEnabled || snap.lastFramePath.isBlank()) return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            runCatching { decodeWithRealBounds(snap.lastFramePath) }.getOrNull()
        }
        if (decoded != null) {
            frameBitmap = decoded.first
            srcWidth = decoded.second
            srcHeight = decoded.third
        }
    }

    // Active loopback refresh (2.5s) so X11 started from Settings also renders live frames.
    LaunchedEffect(snap.active, snap.liveEnabled, snap.display) {
        if (!snap.active || !snap.liveEnabled) return@LaunchedEffect
        while (true) {
            val captured = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = LocalEnvironmentManager.getTmpDir(context)
                    val out = File(tmp, "antipro-desktop-preview.png")
                    val res = LocalEnvironmentManager.executeCommand(
                        "command -v scrot >/dev/null 2>&1 && DISPLAY=${snap.display} scrot -o '${out.absolutePath}'",
                        context,
                        timeoutSeconds = 4
                    )
                    if (res.exitCode == 0) decodeWithRealBounds(out.absolutePath) else null
                }.getOrNull()
            }
            if (captured != null) {
                frameBitmap = captured.first
                srcWidth = captured.second
                srcHeight = captured.third
            }
            delay(2500L)
        }
    }

    Card(
        modifier = modifier
            .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
            .width(if (expanded) 308.dp else 232.dp)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    offsetX += dragAmount.x
                    offsetY += dragAmount.y
                }
            },
        shape = RoundedCornerShape(14.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (snap.active && snap.liveEnabled) Color(0xFF22C55E) else Color(0xFF9CA3AF))
                    )
                    Text(
                        text = "X11 ${snap.display}" + if (snap.elementCount > 0) " · ${snap.elementCount} el" else "",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { DesktopPreviewState.toggleLive() }, modifier = Modifier.size(24.dp)) {
                        Icon(
                            if (snap.liveEnabled) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            contentDescription = if (snap.liveEnabled) "Pause preview" else "Resume preview",
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    IconButton(onClick = { DesktopPreviewState.setVisible(false) }, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Outlined.Close, contentDescription = "Hide preview", modifier = Modifier.size(14.dp))
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (expanded) 184.dp else 132.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF111827)),
                contentAlignment = Alignment.Center
            ) {
                val bmp = frameBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Live X11 desktop preview (tap to click)",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (expanded) 184.dp else 132.dp)
                            .pointerInput(bmp, srcWidth, srcHeight, snap.display) {
                                detectTapGestures { pos ->
                                    val mapped = DesktopPreviewMath.mapFitTapToX11(
                                        tapX = pos.x,
                                        tapY = pos.y,
                                        viewW = size.width.toFloat(),
                                        viewH = size.height.toFloat(),
                                        srcW = if (srcWidth > 0) srcWidth else bmp.width,
                                        srcH = if (srcHeight > 0) srcHeight else bmp.height
                                    ) ?: return@detectTapGestures
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    lastTapLabel = "tap (${mapped.x},${mapped.y})"
                                    scope.launch(Dispatchers.IO) {
                                        try {
                                            LocalEnvironmentManager.executeCommand(
                                                "DISPLAY=${snap.display} xdotool mousemove ${mapped.x} ${mapped.y} click 1",
                                                context,
                                                timeoutSeconds = 5
                                            )
                                        } catch (_: Throwable) {
                                            // xdotool unavailable or display stopped
                                        }
                                    }
                                }
                            },
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text(
                        text = if (snap.active) "Waiting for next GUI frame…" else "Desktop standby (CLI mode)",
                        fontSize = 10.sp,
                        color = Color(0xFFCBD5E1)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = lastTapLabel ?: snap.lastAction,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.height(24.dp)
                ) {
                    Text(if (expanded) "Sm" else "Lg", fontSize = 10.sp, maxLines = 1)
                }
                TextButton(
                    onClick = { try { X11DesktopManager.open(context) } catch (_: Throwable) {} },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(24.dp)
                ) {
                    Icon(Icons.Outlined.OpenInFull, contentDescription = null, modifier = Modifier.size(12.dp))
                    Text(" Full", fontSize = 10.sp, maxLines = 1)
                }
            }
        }
    }
}
