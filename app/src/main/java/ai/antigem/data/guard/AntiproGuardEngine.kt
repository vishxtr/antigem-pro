package ai.antigem.data.guard

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Unified 4-stage `antipro-guard` middleware router:
 * 1. Ingress (binds immutable `sessionId`, `agentId`, `profileId`, `workspaceRoot`)
 * 2. [CapabilityGuard] (per-profile least privilege + path traversal + env scrub)
 * 3. [RiskInterceptor] (chain-aware shell inspection + fail-closed indirection + bounded preview)
 * 4. [GuardAuditLog] (records every Deny / RequireApproval / EscalateStall)
 */
object AntiproGuardEngine {

    private val _activeProfile = MutableStateFlow(CapabilityProfile.BUILDER)
    val activeProfile: StateFlow<CapabilityProfile> = _activeProfile.asStateFlow()

    private val _activeStall = MutableStateFlow<Pair<String, Verdict.EscalateStall>?>(null)
    val activeStall: StateFlow<Pair<String, Verdict.EscalateStall>?> = _activeStall.asStateFlow()

    fun init(homeDir: File) {
        LoopGuard.init(homeDir)
        GuardAuditLog.init(homeDir)
    }

    fun setProfile(profile: CapabilityProfile) {
        _activeProfile.value = profile
    }

    fun evaluate(inv: ToolInvocation): Verdict {
        val capVerdict = CapabilityGuard.evaluate(inv)
        if (capVerdict is Verdict.Deny) {
            GuardAuditLog.record(inv, capVerdict)
            return capVerdict
        }
        val riskVerdict = RiskInterceptor.evaluate(inv)
        val finalVerdict = pickStricter(capVerdict, riskVerdict)
        if (finalVerdict !is Verdict.Allow) {
            GuardAuditLog.record(inv, finalVerdict)
        }
        return finalVerdict
    }

    fun observeOutcome(inv: ToolInvocation, outcome: ToolOutcome): Verdict? {
        val stall = LoopGuard.observe(inv, outcome) as? Verdict.EscalateStall
        if (stall != null) {
            GuardAuditLog.record(inv, stall)
            _activeStall.value = inv.sessionId to stall
        }
        return stall
    }

    fun allowThreeMore(sessionId: String) {
        LoopGuard.allowThreeMore(sessionId)
        if (_activeStall.value?.first == sessionId) {
            _activeStall.value = null
        }
    }

    fun dismissStall() {
        _activeStall.value = null
    }

    private fun pickStricter(a: Verdict?, b: Verdict): Verdict {
        if (a == null || a is Verdict.Allow) return b
        if (a is Verdict.Deny || b is Verdict.Allow) return a
        if (b is Verdict.Deny) return b
        if (a is Verdict.RequireApproval && b is Verdict.RequireApproval) {
            return if (a.riskLevel.rank >= b.riskLevel.rank) a else b
        }
        return a
    }
}
