package ai.antigem.data.pro

import ai.antigem.data.ipc.ProEventBus
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates automatic or 1-tap quota failover across coding agents.
 *
 * When a `429` / `resource_exhausted` / `quota exceeded` error is detected:
 * 1. Marks the current agent exhausted in [QuotaWatcher] (cooldown avoids ping-pong).
 * 2. Saves an atomic checkpoint in [TurnCheckpointStore] so zero progress is lost.
 * 3. Selects the next healthy fallback agent in priority order.
 * 4. Emits a coalesced `agent.failover` event on [ProEventBus] and updates UI state.
 */
object QuotaFailoverCoordinator {

    data class FailoverPlan(
        val chatId: String,
        val fromAgent: AgentKind,
        val toAgent: AgentKind,
        val reason: String,
        val autoExecute: Boolean,
        val timestampMs: Long = System.currentTimeMillis()
    )

    private val _pendingFailover = MutableStateFlow<FailoverPlan?>(null)
    val pendingFailover: StateFlow<FailoverPlan?> = _pendingFailover.asStateFlow()

    fun evaluateError(
        chatId: String,
        currentAgent: AgentKind,
        errorText: String,
        summaryHint: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): FailoverPlan? {
        if (!QuotaWatcher.isQuotaError(errorText)) return null
        QuotaWatcher.markExhausted(currentAgent, nowMs = nowMs)
        val next = QuotaWatcher.nextFallback(currentAgent, nowMs = nowMs) ?: return null

        // Save checkpoint so the next agent can resume cleanly even after process restart.
        TurnCheckpointStore.save(
            chatId = chatId,
            agent = currentAgent.name,
            summary = summaryHint.ifBlank { "Quota limit hit on ${currentAgent.name}; prepared failover to ${next.name}." }
        )

        val plan = FailoverPlan(
            chatId = chatId,
            fromAgent = currentAgent,
            toAgent = next,
            reason = errorText.trim().take(160),
            autoExecute = QuotaWatcher.autoSwitch.value,
            timestampMs = nowMs
        )
        _pendingFailover.value = plan
        ProEventBus.publishCoalesced(
            topic = "agent.failover",
            payload = "${currentAgent.name}->${next.name} auto=${plan.autoExecute} chat=$chatId",
            source = currentAgent.name.lowercase()
        )
        return plan
    }

    fun dismissPending() {
        _pendingFailover.value = null
    }

    fun clearForTests() {
        _pendingFailover.value = null
    }
}
