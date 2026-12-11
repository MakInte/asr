package fieldvoice.capture.sdk

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import fieldvoice.core.model.session.Trigger

/**
 * **The only code that starts or addresses `CaptureService`** (10 §0 item 2: no remote start).
 *
 * - [startShift]: `startForegroundService` from a visible [Activity] (F11, 08 §8.3).
 * - [notificationAction]: immutable `PendingIntent`s for the ongoing notification's buttons; the
 *   system sends them on a notification interaction, which may start a microphone FGS (F11).
 *
 * The service is not exported and has no intent filter, so no other app, FCM message, boot
 * broadcast or server push can reach it. `CaptureStartPathsTest` fails the build if any other main
 * source starts, binds or builds a `PendingIntent` for a service, and the app's merged-manifest check
 * fails if the service becomes exported.
 */
internal object CaptureIntents {
    const val ACTION_START_SHIFT = "fieldvoice.capture.action.START_SHIFT"
    const val ACTION_RECORD = "fieldvoice.capture.action.RECORD"
    const val ACTION_STOP_RECORDING = "fieldvoice.capture.action.STOP_RECORDING"
    const val ACTION_STOP_SHIFT = "fieldvoice.capture.action.STOP_SHIFT"
    const val EXTRA_TRIGGER = "fieldvoice.capture.extra.TRIGGER"

    /** Notification buttons. */
    val NOTIFICATION_ACTIONS = listOf(ACTION_RECORD, ACTION_STOP_RECORDING, ACTION_STOP_SHIFT)

    /** Start shift from the visible screen. */
    fun startShift(from: Activity, source: Trigger) {
        val i = Intent(from, CaptureService::class.java)
            .setAction(ACTION_START_SHIFT)
            .putExtra(EXTRA_TRIGGER, source.name)
        from.startForegroundService(i)
    }

    /** A notification button; [action] is one of [NOTIFICATION_ACTIONS]. */
    fun notificationAction(context: Context, action: String): PendingIntent {
        require(action in NOTIFICATION_ACTIONS) { "not a notification action: $action" }
        val i = Intent(context, CaptureService::class.java)
            .setAction(action)
            .putExtra(EXTRA_TRIGGER, Trigger.NOTIFICATION.name)
        return PendingIntent.getService(
            context, NOTIFICATION_ACTIONS.indexOf(action) + 1, i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    fun trigger(intent: Intent?): Trigger =
        intent?.getStringExtra(EXTRA_TRIGGER)?.let { n -> Trigger.entries.firstOrNull { it.name == n } } ?: Trigger.SYSTEM
}
