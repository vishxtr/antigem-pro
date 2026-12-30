package ai.antigem.data.pro

import android.content.Context
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Global thermal-aware scaling governor tuned for mid-range ARM64 phones
 * (e.g. Moto G54 5G / MediaTek Dimensity 7020, 120 Hz LCD).
 *
 * When Android reports moderate+ thermal throttling (`THERMAL_STATUS_MODERATE` >= 2),
 * background inference threads drop to 1 and decorative infinite animations should pause
 * so frame pacing and battery stay healthy.
 */
object ThermalGovernor {

    private val _thermalStatus = MutableStateFlow(0)
    val thermalStatus: StateFlow<Int> = _thermalStatus.asStateFlow()

    /** Safe CPU thread cap given device core count and Android thermal status (0 = none .. 6 = shutdown). */
    fun recommendedThreads(cpuCores: Int, thermalStatus: Int = _thermalStatus.value): Int {
        val base = LocalModelRegistry.recommendedMobileThreads(cpuCores)
        return when {
            thermalStatus >= 3 -> 1
            thermalStatus >= 2 -> 1
            else -> base
        }
    }

    /** True when decorative infinite animations (orb pulse, shimmer, bot idle) should pause. */
    fun shouldPauseDecorativeAnimations(thermalStatus: Int = _thermalStatus.value): Boolean =
        thermalStatus >= 2

    /** True when non-urgent background indexing/sync should defer. */
    fun shouldDeferBackgroundWork(thermalStatus: Int = _thermalStatus.value): Boolean =
        thermalStatus >= 3

    /** Refreshes the cached thermal status from Android's [PowerManager] safely. */
    fun refresh(context: Context): Int {
        val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.currentThermalStatus ?: 0
            }.getOrDefault(0)
        } else {
            0
        }
        _thermalStatus.value = status.coerceAtLeast(0)
        return _thermalStatus.value
    }

    /** Updates thermal status directly (useful for unit tests and system callbacks). */
    fun setStatusForTest(status: Int) {
        _thermalStatus.value = status.coerceAtLeast(0)
    }

    fun compactLabel(thermalStatus: Int = _thermalStatus.value): String = when {
        thermalStatus >= 4 -> "CRITICAL (1 thr · pause bg)"
        thermalStatus >= 3 -> "SEVERE (1 thr · defer bg)"
        thermalStatus == 2 -> "MODERATE (1 thr · calm UI)"
        thermalStatus == 1 -> "LIGHT (2 thr)"
        else -> "COOL (2 thr)"
    }
}
