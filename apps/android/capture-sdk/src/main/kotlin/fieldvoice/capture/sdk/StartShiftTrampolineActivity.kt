package fieldvoice.capture.sdk

import android.app.Activity
import android.content.Intent
import android.util.Log
import androidx.annotation.VisibleForTesting
import fieldvoice.capture.sdk.CaptureSdk.TAG
import fieldvoice.core.model.session.Trigger

/**
 * The visible, translucent step between a tile, widget or "Start shift" notification and the capture
 * service (08 §8.1, §8.3). A Quick Settings tile isn't on the list of starts that may create a
 * microphone FGS (F11), so the tile opens this activity instead, and the shift starts here once the
 * activity is resumed (the app is then in the foreground). Widget and notification taps come here as
 * well, so a failed preflight can open the app's permission screen.
 *
 * Not exported: only this app's own PendingIntents ([CaptureIntents.trampoline]) can open it.
 */
class StartShiftTrampolineActivity : Activity() {
    private var handled = false

    override fun onResume() {
        super.onResume()
        if (handled) return
        handled = true
        val source = CaptureIntents.trampolineSource(intent)
        when (val r = starter(this, source)) {
            StartResult.Started -> Unit
            is StartResult.Blocked -> openApp()
            is StartResult.Failed -> Log.w(TAG, "start shift from $source failed", r.error)
        }
        finish()
    }

    /**
     * Preflight failed (consent not accepted, notifications off (F7), or no microphone): show the app,
     * which opens onboarding at the first blocking step (T2.8, 08 §8.2).
     */
    private fun openApp() {
        packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?.let(::startActivity)
    }

    internal companion object {
        @VisibleForTesting
        @Volatile
        var starter: (Activity, Trigger) -> StartResult = { a, source -> CaptureSdk.startShift(a, source) }
    }
}
