package app.motrix.android

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Starts and stops Motrix from the quick settings panel. */
class MotrixTile : TileService() {
    private val observer = { state: MotrixService.State -> show(state) }

    /** The panel is open. */
    override fun onStartListening() = MotrixService.observe(observer)

    override fun onStopListening() = MotrixService.forget(observer)

    override fun onClick() {
        MotrixService.send(this, if (runs(MotrixService.state)) MotrixService.ACTION_QUIT else null)
    }

    private fun show(state: MotrixService.State) {
        val tile = qsTile ?: return
        tile.state = if (runs(state)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    private fun runs(state: MotrixService.State) = state is MotrixService.State.Ready || state is MotrixService.State.Starting
}
