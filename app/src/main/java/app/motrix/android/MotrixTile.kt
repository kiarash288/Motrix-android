package app.motrix.android

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Starts and stops Motrix from the quick settings panel. */
class MotrixTile : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        tile.state = if (running()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        MotrixService.send(this, if (running()) MotrixService.ACTION_QUIT else null)
    }

    private fun running() = MotrixService.state.let { it is MotrixService.State.Ready || it is MotrixService.State.Starting }

    companion object {
        fun refresh(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, MotrixTile::class.java)) }
        }
    }
}
