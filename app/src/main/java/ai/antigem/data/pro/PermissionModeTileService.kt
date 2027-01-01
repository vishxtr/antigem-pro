package ai.antigem.data.pro

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile to cycle AntiGem Pro's [TaintFirewall.PermissionMode] in one tap
 * (`Chat Only` → `Always Ask` → `Smart Approve` → `Auto (Safe)`).
 */
class PermissionModeTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateUi()
    }

    override fun onClick() {
        super.onClick()
        val modes = TaintFirewall.PermissionMode.entries
        val cur = SecurityGatekeeper.permissionMode
        val next = modes[(modes.indexOf(cur) + 1) % modes.size]
        SecurityGatekeeper.permissionMode = next
        updateUi()
    }

    private fun updateUi() {
        val mode = SecurityGatekeeper.permissionMode
        qsTile?.apply {
            state = when (mode) {
                TaintFirewall.PermissionMode.AUTO -> Tile.STATE_ACTIVE
                TaintFirewall.PermissionMode.CHAT_ONLY -> Tile.STATE_INACTIVE
                else -> Tile.STATE_ACTIVE
            }
            label = "AntiGem Mode"
            if (Build.VERSION.SDK_INT >= 29) {
                subtitle = mode.label
            }
            updateTile()
        }
    }
}
