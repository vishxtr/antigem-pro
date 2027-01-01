package ai.antigem.data.pro

import kotlin.math.roundToInt

/**
 * Pure-Kotlin coordinate mapping math between an Android preview box (`viewW x viewH`)
 * and the real X11 framebuffer (`srcW x srcH`).
 *
 * Prevents tap-to-click drift caused by:
 * - Assuming `inSampleSize = 2` yields an exact 2x downscale (odd dimensions drift).
 * - Linearly scaling across a `ContentScale.Crop` or `ContentScale.Fit` box whose aspect ratio
 *   differs from the X11 display (e.g., 1280x1024 = 5:4 vs 232x116 = 2:1).
 */
object DesktopPreviewMath {

    data class X11Point(val x: Int, val y: Int)

    /**
     * Maps a tap `(tapX, tapY)` in preview-view pixels to X11 framebuffer pixels under
     * `ContentScale.Fit` (letterboxed).
     *
     * Returns `null` if the dimensions are invalid or the tap lands inside the black letterbox bars.
     */
    fun mapFitTapToX11(
        tapX: Float,
        tapY: Float,
        viewW: Float,
        viewH: Float,
        srcW: Int,
        srcH: Int
    ): X11Point? {
        if (viewW <= 0f || viewH <= 0f || srcW <= 0 || srcH <= 0) return null
        val scale = minOf(viewW / srcW.toFloat(), viewH / srcH.toFloat())
        if (scale <= 0f || !scale.isFinite()) return null
        val drawnW = srcW * scale
        val drawnH = srcH * scale
        val padX = (viewW - drawnW) * 0.5f
        val padY = (viewH - drawnH) * 0.5f
        val relX = tapX - padX
        val relY = tapY - padY
        if (relX < 0f || relY < 0f || relX > drawnW || relY > drawnH) return null
        val x = (relX / scale).roundToInt().coerceIn(0, (srcW - 1).coerceAtLeast(0))
        val y = (relY / scale).roundToInt().coerceIn(0, (srcH - 1).coerceAtLeast(0))
        return X11Point(x, y)
    }

    /**
     * Computes a power-of-2 `inSampleSize` so the decoded preview bitmap stays crisp yet light
     * on memory (no OOM on 12 GB Moto G54 even for 4K screenshots).
     */
    fun computeInSampleSize(srcW: Int, srcH: Int, maxDim: Int = 960): Int {
        if (srcW <= 0 || srcH <= 0 || maxDim <= 0) return 1
        var sample = 1
        val largest = maxOf(srcW, srcH)
        while ((largest / sample) > maxDim && sample < 16) {
            sample *= 2
        }
        return sample
    }
}
