package ai.antigem.data.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles direct Approve / Deny notification action buttons for **Medium Risk**
 * `antipro-guard` requests (`requireBiometric == false`) without opening the app.
 */
class GuardApprovalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.trim().orEmpty()
        if (requestId.isEmpty()) return
        val granted = when (intent.action) {
            ACTION_APPROVE -> true
            ACTION_DENY -> false
            else -> return
        }
        PendingApprovalQueue.resolve(requestId, granted)
    }

    companion object {
        const val ACTION_APPROVE = "ai.antigem.guard.ACTION_APPROVE"
        const val ACTION_DENY = "ai.antigem.guard.ACTION_DENY"
        const val EXTRA_REQUEST_ID = "guard_request_id"
    }
}
