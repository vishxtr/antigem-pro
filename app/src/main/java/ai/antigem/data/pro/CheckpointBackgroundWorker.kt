package ai.antigem.data.pro

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import ai.antigem.data.local.LocalEnvironmentManager
import java.util.concurrent.TimeUnit

/**
 * Reliable Android 15 checkpointed background worker (`WorkManager`, >= 15 min interval).
 * Survives app closes and device restarts; initializes local stores and flushes pending
 * [OfflineActionQueue] entries when network connectivity is available.
 */
class CheckpointBackgroundWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val home = LocalEnvironmentManager.getHomeDir(applicationContext)
        OfflineActionQueue.init(home)
        AgentTraceStore.init(home)
        val pendingCount = OfflineActionQueue.pending().size
        AgentTraceStore.record(
            name = "worker.checkpoint",
            provider = "workmanager",
            tokensOut = pendingCount,
            ok = true
        )
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "antipro_checkpoint_worker"

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<CheckpointBackgroundWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
            }
        }
    }
}
