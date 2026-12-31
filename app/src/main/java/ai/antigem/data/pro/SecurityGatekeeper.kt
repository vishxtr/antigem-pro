package ai.antigem.data.pro

import android.content.Context
import ai.antigem.data.security.UserConfirm

/**
 * Single unified security gatekeeper for autonomous agent mutations.
 * Checks active scoped grants in [SettingsApprovalStore] (`session` / `24h` / `always`)
 * before prompting the user once via [UserConfirm.ask].
 */
object SecurityGatekeeper {

    @Volatile
    var permissionMode: TaintFirewall.PermissionMode = TaintFirewall.PermissionMode.SMART_APPROVE

    suspend fun checkOrAsk(
        context: Context,
        grantKey: String,
        proposedValue: String,
        title: String,
        message: String,
        scope: String = "24h",
        reason: String = ""
    ): Boolean {
        if (permissionMode == TaintFirewall.PermissionMode.CHAT_ONLY) {
            return false
        }
        if (SettingsApprovalStore.hasActiveGrant(grantKey)) {
            return true
        }
        val approved = UserConfirm.ask(
            context = context,
            title = title,
            message = message
        )
        if (approved) {
            SettingsApprovalStore.recordGrant(context, grantKey, proposedValue, scope, reason)
        }
        return approved
    }

    suspend fun checkWithFirewall(
        context: Context,
        toolName: String,
        provenance: TaintFirewall.TrustLevel,
        title: String,
        message: String,
        scope: String = "session",
        reason: String = ""
    ): Boolean = when (TaintFirewall.evaluateToolCall(toolName, provenance, permissionMode)) {
        TaintFirewall.PolicyDecision.ALLOW -> true
        TaintFirewall.PolicyDecision.BLOCK -> false
        TaintFirewall.PolicyDecision.REQUIRE_CONFIRM -> checkOrAsk(
            context = context,
            grantKey = "fw:$toolName",
            proposedValue = toolName,
            title = title,
            message = message,
            scope = scope,
            reason = reason
        )
    }
}

