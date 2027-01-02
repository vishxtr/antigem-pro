package ai.antigem.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloseFullscreen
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.pro.DesktopPreviewMath
import ai.antigem.data.pro.DesktopPreviewState
import ai.antigem.data.x11.X11DesktopManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Integrated floating Mini Preview + true In-App Fullscreen viewer for Termux:X11 (`DISPLAY=:0`).
 *
 * Key upgrades (v62):
 * - **In-app `Full` mode** expands right inside AntiGem Pro (never dumps you into an external
 *   `"Not connected"` `ai.antigem.x11` screen). External `X11` launch stays available as a
 *   separate button when desired.
 * - **Smooth JPEG streaming** (`scrot -o -q 60 frame.jpg` or `ffmpeg` MJPEG pipe) instead of
 *   the old 2.5s lossless PNG slideshow, with live FPS readout and `Smooth`/`Eco` toggle.
 * - **One-tap Audio bridge toggle** (`PULSE_SERVER=127.0.0.1` via Termux PulseAudio) so
 *   YouTube/video inside XFCE/Chromium plays audio directly through Android speakers.
 * - **Exact `ContentScale.Fit` tap mapping** via [DesktopPreviewMath.mapFitTapToX11].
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
            inSampleSize = DesktopPreviewMath.computeInSampleSize(
                realW,
                realH,
                maxDim = if (snap.fullscreen) 1280 else 720
            )
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
        return Triple(bmp, realW, realH)
    }

    // Idle auto-pause after 5 minutes without interaction in Mini mode to save battery.
    LaunchedEffect(snap.updatedAtMs, snap.liveEnabled, snap.active, snap.fullscreen) {
        if (!snap.liveEnabled || !snap.active || snap.fullscreen) return@LaunchedEffect
        delay(5 * 60 * 1000L)
        if (DesktopPreviewState.state.value.liveEnabled && !DesktopPreviewState.state.value.fullscreen) {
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

    // Fast loopback JPEG stream (Smooth ~8–15 FPS when active; Eco 1.5s to save battery).
    LaunchedEffect(snap.active, snap.liveEnabled, snap.smoothMode, snap.fullscreen, snap.display) {
        if (!snap.active || !snap.liveEnabled) {
            DesktopPreviewState.setFps(0)
            return@LaunchedEffect
        }
        val tmp = LocalEnvironmentManager.getTmpDir(context)
        val jpg = File(tmp, "antipro-desktop-preview.jpg")
        val jpgTmp = File(tmp, "antipro-desktop-preview.tmp.jpg")
        val q = if (snap.fullscreen) 72 else 55
        var frameCount = 0
        var windowStart = System.currentTimeMillis()
        while (isActive) {
            val captured = withContext(Dispatchers.IO) {
                try {
                    val cmd = if (snap.smoothMode) {
                        "DISPLAY=${snap.display} scrot -o -q $q '${jpgTmp.absolutePath}' && mv -f '${jpgTmp.absolutePath}' '${jpg.absolutePath}'"
                    } else {
                        "DISPLAY=${snap.display} scrot -o -q 45 '${jpg.absolutePath}'"
                    }
                    val res = LocalEnvironmentManager.executeCommand(cmd, context, timeoutSeconds = 3)
                    if (res.exitCode == 0) decodeWithRealBounds(jpg.absolutePath) else null
                } catch (_: Throwable) {
                    null
                }
            }
            if (captured != null) {
                frameBitmap = captured.first
                srcWidth = captured.second
                srcHeight = captured.third
                frameCount++
                val now = System.currentTimeMillis()
                val elapsed = now - windowStart
                if (elapsed >= 1000L) {
                    DesktopPreviewState.setFps(((frameCount * 1000L) / elapsed).toInt().coerceAtLeast(1))
                    frameCount = 0
                    windowStart = now
                }
            }
            delay(if (snap.smoothMode) 40L else 1500L)
        }
    }

    val sendTap: (Float, Float, Float, Float, Bitmap) -> Unit = { tapX, tapY, viewW, viewH, bmp ->
        val mapped = DesktopPreviewMath.mapFitTapToX11(
            tapX = tapX,
            tapY = tapY,
            viewW = viewW,
            viewH = viewH,
            srcW = if (srcWidth > 0) srcWidth else bmp.width,
            srcH = if (srcHeight > 0) srcHeight else bmp.height
        )
        if (mapped != null) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            lastTapLabel = "tap (${mapped.x},${mapped.y})"
            scope.launch(Dispatchers.IO) {
                try {
                    LocalEnvironmentManager.executeCommand(
                        "DISPLAY=${snap.display} xdotool mousemove ${mapped.x} ${mapped.y} click 1",
                        context,
                        timeoutSeconds = 4
                    )
                } catch (_: Throwable) {
                    // xdotool unavailable or display stopped
                }
            }
        }
    }

    // ---- INTEGRATED IN-APP FULLSCREEN MODE (avoids external "Not connected") ----
    if (snap.fullscreen) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Compact top control bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0F172A))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (snap.active && snap.liveEnabled) Color(0xFF22C55E) else Color(0xFF9CA3AF))
                        )
                        Text(
                            text = "X11 ${snap.display}" + if (snap.fps > 0) " · ${snap.fps}fps" else "",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = { DesktopPreviewState.toggleSmooth() },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text(
                                if (snap.smoothMode) "Smooth" else "Eco",
                                color = if (snap.smoothMode) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                                fontSize = 11.sp
                            )
                        }
                        IconButton(
                            onClick = {
                                if (snap.audioEnabled) X11DesktopManager.stopAudio()
                                else X11DesktopManager.startAudio()
                            },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                if (snap.audioEnabled) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff,
                                contentDescription = if (snap.audioEnabled) "Mute X11 audio" else "Enable X11 audio",
                                tint = if (snap.audioEnabled) Color(0xFF22C55E) else Color(0xFF94A3B8),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        IconButton(
                            onClick = { DesktopPreviewState.toggleLive() },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                if (snap.liveEnabled) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                contentDescription = if (snap.liveEnabled) "Pause" else "Resume",
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        TextButton(
                            onClick = { try { X11DesktopManager.open(context) } catch (_: Throwable) {} },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text("X11 App", color = Color(0xFFCBD5E1), fontSize = 11.sp)
                        }
                        IconButton(
                            onClick = { DesktopPreviewState.setFullscreen(false) },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Outlined.CloseFullscreen,
                                contentDescription = "Back to mini",
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                // Full interactive X11 canvas
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = frameBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Integrated full-screen X11 desktop",
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(bmp, srcWidth, srcHeight, snap.display) {
                                    detectTapGestures { pos ->
                                        sendTap(pos.x, pos.y, size.width.toFloat(), size.height.toFloat(), bmp)
                                    }
                                },
                            contentScale = ContentScale.Fit
                        )
                    } else {
                        Text(
                            text = if (snap.active) "Starting live X11 stream…" else "X11 desktop is not running",
                            color = Color(0xFFCBD5E1),
                            fontSize = 13.sp
                        )
                    }
                }

                // Compact virtual X11 key strip (usable without a physical keyboard)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1E293B))
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val keys = listOf(
                        "Esc" to "key Escape",
                        "Tab" to "key Tab",
                        "Space" to "key space",
                        "Enter" to "key Return",
                        "Back" to "key BackSpace",
                        "Ctrl+L" to "key ctrl+l",
                        "Up" to "key Up",
                        "Down" to "key Down",
                        "PgUp" to "key Prior",
                        "PgDn" to "key Next",
                        "RClick" to "click 3"
                    )
                    keys.forEach { (label, xdoArg) ->
                        TextButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                lastTapLabel = label
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        LocalEnvironmentManager.executeCommand(
                                            "DISPLAY=${snap.display} xdotool $xdoArg",
                                            context,
                                            timeoutSeconds = 4
                                        )
                                    } catch (_: Throwable) {}
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text(label, color = Color(0xFFE2E8F0), fontSize = 10.sp, maxLines = 1)
                        }
                    }
                }

                // Bottom status strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0F172A))
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = lastTapLabel ?: snap.lastAction,
                        color = Color(0xFF94A3B8),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (snap.audioEnabled) "Audio ON (PulseAudio)" else "Audio OFF (tap speaker)",
                        color = if (snap.audioEnabled) Color(0xFF22C55E) else Color(0xFF94A3B8),
                        fontSize = 10.sp
                    )
                }
            }
        }
        return
    }

    // ---- DRAGGABLE FLOATING MINI PREVIEW ----
    Card(
        modifier = modifier
            .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
            .width(if (expanded) 316.dp else 240.dp)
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
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (snap.active && snap.liveEnabled) Color(0xFF22C55E) else Color(0xFF9CA3AF))
                    )
                    Text(
                        text = "X11 ${snap.display}" + if (snap.fps > 0) " · ${snap.fps}fps" else if (snap.elementCount > 0) " · ${snap.elementCount} el" else "",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            if (snap.audioEnabled) X11DesktopManager.stopAudio()
                            else X11DesktopManager.startAudio()
                        },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            if (snap.audioEnabled) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff,
                            contentDescription = if (snap.audioEnabled) "Mute X11 audio" else "Enable X11 audio",
                            tint = if (snap.audioEnabled) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                    }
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
                    .height(if (expanded) 188.dp else 136.dp)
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
                            .height(if (expanded) 188.dp else 136.dp)
                            .pointerInput(bmp, srcWidth, srcHeight, snap.display) {
                                detectTapGestures { pos ->
                                    sendTap(pos.x, pos.y, size.width.toFloat(), size.height.toFloat(), bmp)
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
                    onClick = { DesktopPreviewState.setFullscreen(true) },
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
