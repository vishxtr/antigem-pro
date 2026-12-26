package ai.antigem.data.pro

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import ai.antigem.data.ipc.ProEventBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.TimeUnit

/**
 * Generates and schedules a compact daily briefing summarizing:
 * - RTK token savings
 * - Property CRM open pipeline
 * - Pending Self-Improve L0/L1 items
 * - Active Swarm workers
 * - Pending quota failover (if any)
 */
object DailyBriefingManager {

    private const val WORK_NAME = "antipro_daily_briefing"

    private val _lastBriefing = MutableStateFlow("")
    val lastBriefing: StateFlow<String> = _lastBriefing.asStateFlow()

    fun generateText(): String {
        val rtkTok = ToolOutputTrimmer.estimatedTokensSaved()
        val rtkCmd = ToolOutputTrimmer.commandsCompressed()
        val crm = PropertyCrmStore.summaryLine()
        val improve = SelfImproveQueue.pendingCount()
        val swarmActive = SwarmBoard.state.value.workers.count {
            it.status == SwarmBoard.WorkerStatus.WORKING || it.status == SwarmBoard.WorkerStatus.WAITING
        }
        val failover = QuotaFailoverCoordinator.pendingFailover.value

        val text = buildString {
            appendLine("Daily Briefing (AntiGem Pro)")
            appendLine("• RTK saved: ~$rtkTok tok ($rtkCmd cmds)")
            appendLine("• $crm")
            appendLine("• Self-Improve pending: $improve")
            appendLine("• Swarm active workers: $swarmActive")
            if (failover != null) {
                appendLine("• Failover alert: ${failover.fromAgent.name} → ${failover.toAgent.name}")
            }
        }.trim()
        _lastBriefing.value = text
        return text
    }

    fun schedulePeriodic(context: Context) {
        val req = PeriodicWorkRequestBuilder<DailyBriefingWorker>(24, TimeUnit.HOURS).build()
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}

class DailyBriefingWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {
    override fun doWork(): Result {
        val text = DailyBriefingManager.generateText()
        ProEventBus.publishCoalesced("briefing.daily", text.replace("\n", " | "), "workmanager")
        return Result.success()
    }
}
