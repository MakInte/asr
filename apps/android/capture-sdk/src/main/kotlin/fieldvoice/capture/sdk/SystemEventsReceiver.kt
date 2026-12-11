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
 * (F12), and listening never restarts on its own (08 §2.6 step 5). If a shift was running when the
 * phone restarted or the app was updated, this posts "Shift interrupted by restart — tap to start";
 * the tap opens the visible trampoline. It **only** posts that notification.
 *
 * Recovery of unsealed Sessions needs no code here: the broadcast starts the process, and
 * `Application.onCreate` → `CaptureSdk.configure` runs it.
 *
 * Exported because the system sends these broadcasts; both are protected, so other apps can't send
 * them, and `intentMatchingFlags` / the action check below drop anything else.
 */
class SystemEventsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        val marker = ShiftMarker(context)
        val shiftBoot = marker.activeBoot() ?: return
        marker.set(false)
        // Only the shift this restart cut short: a reboot ends the previous boot's shift, an update the
        // current one. A marker left by an older kill (T2.9's "Tap to resume" case) gets no prompt.
        val boot = ShiftMarker.bootCount(context)
        val expected = if (intent.action == Intent.ACTION_BOOT_COMPLETED) boot - 1 else boot
        if (boot >= 0 && shiftBoot != expected) return
        val route = TriggerPolicy.route(EntryPoint.BOOT, TriggerCommand.START_SHIFT, TriggerContext(UiPhase.OFF))
        if (route != TriggerRoute.PostStartShiftPrompt) return
        val posted = CaptureNotifications(context).postStartShiftPrompt()
        Log.i(TAG, "${intent.action}: shift was running, start-shift prompt posted=$posted")
    }

    internal companion object {
        val ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}

/**
 * Whether a shift was running, kept across process death and reboot so [SystemEventsReceiver] knows
 * to prompt. Holds only the boot count the shift started in: no ids, no content. Replaced by the
 * Room snapshot when T2.9 lands.
 */
internal class ShiftMarker(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The boot count when the running shift started, or null if no shift is running. */
    fun activeBoot(): Int? = if (prefs.contains(KEY_BOOT)) prefs.getInt(KEY_BOOT, -1) else null

    fun set(active: Boolean) {
        if ((activeBoot() != null) == active) return
        val e = prefs.edit()
        if (active) e.putInt(KEY_BOOT, bootCount(context)) else e.remove(KEY_BOOT)
        e.apply()
    }

    companion object {
        const val PREFS = "fieldvoice.shift"
        const val KEY_BOOT = "active_boot"

        /** `Settings.Global.BOOT_COUNT`, or -1 if the device doesn't report it. */
        fun bootCount(context: Context): Int =
            android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    }
}
