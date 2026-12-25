package ai.antigem.data.pro

import android.content.Context
import ai.antigem.data.security.UserConfirm

/**
 * Single unified security gatekeeper for autonomous agent mutations.
 * Checks active scoped grants in [SettingsApprovalStore] (`session` / `24h` / `always`)
 * before prompting the user once via [UserConfirm.ask].
 */
object SecurityGatekeeper {

    suspend fun checkOrAsk(
        context: Context,
        grantKey: String,
        proposedValue: String,
        title: String,
        message: String,
        scope: String = "24h",
        reason: String = ""
    ): Boolean {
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
}
