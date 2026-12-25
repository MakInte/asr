package fieldvoice.capture.sdk

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import fieldvoice.capture.sdk.trigger.EntryPoint
import fieldvoice.capture.sdk.trigger.TriggerCommand
import fieldvoice.capture.sdk.trigger.TriggerRoute
import fieldvoice.core.model.session.Trigger

/**
 * Quick Settings tile "Shift" (08 §8.1, §8.3): toggles the shift.
 *
 * A tile click is **not** on the list of starts that may create a microphone FGS (F11), so with no
 * shift it opens [StartShiftTrampolineActivity] with `startActivityAndCollapse`, and the shift starts
 * from that visible activity. With a shift running, Stop shift goes straight to the service (through
 * [CaptureSdk.handle], i.e. the reducer). The tile never starts the service itself.
 */
class ShiftTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        render()
    }

    override fun onClick() {
        super.onClick()
        when (CaptureSdk.handle(EntryPoint.TILE, TriggerCommand.TOGGLE_SHIFT)) {
            TriggerRoute.OpenTrampoline -> if (isLocked) unlockAndRun { openTrampoline() } else openTrampoline()
            else -> Unit
        }
        render()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openTrampoline() {
        if (Build.VERSION.SDK_INT >= 34) {
            // The PendingIntent form is required from API 34 (08 §8.3).
            startActivityAndCollapse(CaptureIntents.trampolinePendingIntent(this, Trigger.TILE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(CaptureIntents.trampoline(this, Trigger.TILE))
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val phase = CaptureSdk.shift.value.phase
        tile.state = if (phase == UiPhase.OFF) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.label = getString(R.string.fv_tile_label)
        tile.subtitle = getString(
            when (phase) {
                UiPhase.OFF -> R.string.fv_tile_off
                UiPhase.RECORDING -> R.string.fv_tile_recording
                UiPhase.LISTENING, UiPhase.PAUSED -> R.string.fv_tile_on
            },
        )
        tile.updateTile()
    }

    companion object {
        /** Asks the system to rebind the tile so it redraws (called on every shift phase change). */
        internal fun requestUpdate(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, ShiftTileService::class.java)) }
        }
    }
}
