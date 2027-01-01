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
        val pendingBefore = OfflineActionQueue.pending().size
        val (okCount, failCount) = OfflineActionQueue.processBatch(limit = 10, ::replayAction)
        AgentTraceStore.record(
            name = "worker.checkpoint",
            provider = "workmanager",
            tokensIn = pendingBefore,
            tokensOut = okCount,
            ok = failCount == 0,
            error = if (failCount > 0) "offline_queue_failures=$failCount" else ""
        )
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "antipro_checkpoint_worker"

        /**
         * Replays a single persisted [OfflineActionQueue.QueuedAction].
         * Supported kinds:
         * - `event`: publishes payload to `ProEventBus` topic `offline.replay`
         * - `trace`: records a span in `AgentTraceStore`
         * - `semantic`: indexes `id|source|text` (or raw text) in `SemanticMemoryIndex`
         */
        fun replayAction(action: OfflineActionQueue.QueuedAction): Boolean = when (action.kind) {
            "event" -> {
                ai.antigem.data.ipc.ProEventBus.publish(
                    topic = "offline.replay",
                    payload = action.payload,
                    source = "checkpoint_worker"
                )
                true
            }
            "trace" -> {
                AgentTraceStore.record(
                    name = "offline.replay.trace",
                    provider = "offline_queue",
                    tokensOut = action.payload.length,
                    ok = true
                )
                true
            }
            "semantic" -> {
                val parts = action.payload.split('|', limit = 3)
                if (parts.size == 3 && parts[0].isNotBlank() && parts[2].isNotBlank()) {
                    SemanticMemoryIndex.upsert(parts[0].trim(), parts[1].trim().ifEmpty { "offline" }, parts[2].trim())
                } else if (action.payload.isNotBlank()) {
                    SemanticMemoryIndex.upsert("offline:${action.id}", "offline", action.payload)
                }
                true
            }
            else -> false
        }

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<CheckpointBackgroundWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            try {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
            } catch (_: Throwable) {
                // WorkManager may be unavailable in restricted or test environments
            }
        }
    }
}
