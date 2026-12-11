package fieldvoice.capture.sdk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import fieldvoice.capture.sdk.CaptureSdk.TAG
import fieldvoice.capture.sdk.trigger.EntryPoint
import fieldvoice.capture.sdk.trigger.TriggerCommand
import fieldvoice.capture.sdk.trigger.TriggerContext
import fieldvoice.capture.sdk.trigger.TriggerPolicy
import fieldvoice.capture.sdk.trigger.TriggerRoute

/**
 * `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` (08 E15). A microphone FGS can't be started from these
 * (F12), and listening never restarts on its own (08 §2.6 step 5).
 *
 * The broadcast starts the process, so `Application.onCreate` → `CaptureSdk.configure` already runs
 * startup recovery (T2.9): it seals what the restart cut short and, from the recovery snapshot, posts
 * "Shift interrupted by restart — tap to start" (`RecoveryAlert.RESTART`) or "Recording interrupted".
 * Here we only keep the process alive until that has finished. If the host app never configured the
 * SDK, the snapshot alone decides whether to post the prompt (T2.7's behaviour).
 *
 * Exported because the system sends these broadcasts; both are protected, so other apps can't send
 * them, and `intentMatchingFlags` / the action check below drop anything else.
 */
class SystemEventsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        if (CaptureSdk.isConfigured) {
            val pending = goAsync()
            Thread({
                try {
                    val done = CaptureSdk.awaitRecovery(RECOVERY_WAIT_MS)
                    Log.i(TAG, "${intent.action}: startup recovery finished=$done")
                } finally {
                    pending?.finish()
                }
            }, "fv-boot").start()
            return
        }
        val snap = PrefsSnapshotStore(context).load()?.takeIf { it.active } ?: return
        // Only the shift this restart cut short: a reboot ends the previous boot's shift, an update the
        // current one.
        val boot = PrefsSnapshotStore.bootCount(context)
        val expected = if (intent.action == Intent.ACTION_BOOT_COMPLETED) boot - 1 else boot
        if (boot >= 0 && snap.boot != expected) return
        val route = TriggerPolicy.route(EntryPoint.BOOT, TriggerCommand.START_SHIFT, TriggerContext(UiPhase.OFF))
        if (route != TriggerRoute.PostStartShiftPrompt) return
        val posted = CaptureNotifications(context).postStartShiftPrompt()
        Log.i(TAG, "${intent.action}: shift was running, start-shift prompt posted=$posted")
    }

    internal companion object {
        val ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
        /** A receiver has about 10 s; recovery of one cut-short Session takes well under that. */
        const val RECOVERY_WAIT_MS = 8_000L
    }
}
