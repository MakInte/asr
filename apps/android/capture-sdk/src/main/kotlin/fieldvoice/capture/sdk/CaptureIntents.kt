package fieldvoice.capture.sdk

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import fieldvoice.core.model.session.Trigger

/**
 * **The only code that starts or addresses `CaptureService`** (10 §0 item 2: no remote start).
 *
 * - [startShift]: `startForegroundService` from a visible [Activity] (F11, 08 §8.3): the app's screen
 *   or [StartShiftTrampolineActivity], which the tile, widget and "Start shift" notification open.
 * - [notificationAction]: immutable `PendingIntent`s for the ongoing notification's buttons (the
 *   system sends them on a notification interaction, which may start a microphone FGS, F11) and its
 *   delete intent (F6), which only reaches a service that is already running.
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
    /** The ongoing notification's `deleteIntent` (F6): the worker swiped it away. Never starts a shift. */
    const val ACTION_NOTIFICATION_DISMISSED = "fieldvoice.capture.action.NOTIFICATION_DISMISSED"
    /** Pause listening for [DEFAULT_PAUSE_MS] (04 §2.5: the notification's one-tap pause). */
    const val ACTION_PAUSE = "fieldvoice.capture.action.PAUSE"
    const val ACTION_RESUME = "fieldvoice.capture.action.RESUME"
    /** "Mark urgent" on the recording notification (T3.6, 12 R7): a local signal, like the Hazard button. */
    const val ACTION_URGENT = "fieldvoice.capture.action.URGENT"
    /** The notification's pause: 15 minutes (04 §2.5's shortest option). */
    const val DEFAULT_PAUSE_MS = 15 * 60_000L
    const val EXTRA_TRIGGER = "fieldvoice.capture.extra.TRIGGER"
    /** Set only by [startShift]: the reducer's `fromVisibleUi` (08 §2.4 row 1). */
    const val EXTRA_FROM_VISIBLE_UI = "fieldvoice.capture.extra.FROM_VISIBLE_UI"

    /** Entry points that reach Start shift through the trampoline (08 §8.3). */
    val TRAMPOLINE_SOURCES = setOf(Trigger.TILE, Trigger.WIDGET, Trigger.NOTIFICATION)

    /** Notification buttons, and the notification's delete intent. */
    val NOTIFICATION_ACTIONS = listOf(
        ACTION_RECORD, ACTION_STOP_RECORDING, ACTION_STOP_SHIFT, ACTION_NOTIFICATION_DISMISSED, ACTION_PAUSE, ACTION_RESUME,
        ACTION_URGENT,
    )

    /** Start shift from a visible screen; [source] is the entry point that led there. */
    fun startShift(from: Activity, source: Trigger) {
        val i = Intent(from, CaptureService::class.java)
            .setAction(ACTION_START_SHIFT)
            .putExtra(EXTRA_TRIGGER, source.name)
            .putExtra(EXTRA_FROM_VISIBLE_UI, true)
        from.startForegroundService(i)
    }

    /** Opens the visible trampoline, which starts the shift. Explicit; the activity isn't exported. */
    fun trampoline(context: Context, source: Trigger): Intent {
        require(source in TRAMPOLINE_SOURCES) { "not a trampoline source: $source" }
        return Intent(context, StartShiftTrampolineActivity::class.java)
            .putExtra(EXTRA_TRIGGER, source.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }

    fun trampolinePendingIntent(context: Context, source: Trigger): PendingIntent = PendingIntent.getActivity(
        context, TRAMPOLINE_REQUEST + source.ordinal, trampoline(context, source),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The trampoline's source; anything unexpected counts as the tile. */
    fun trampolineSource(intent: Intent?): Trigger = trigger(intent).takeIf { it in TRAMPOLINE_SOURCES } ?: Trigger.TILE

    fun fromVisibleUi(intent: Intent?): Boolean = intent?.getBooleanExtra(EXTRA_FROM_VISIBLE_UI, false) == true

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

    private const val TRAMPOLINE_REQUEST = 100

    fun trigger(intent: Intent?): Trigger =
        intent?.getStringExtra(EXTRA_TRIGGER)?.let { n -> Trigger.entries.firstOrNull { it.name == n } } ?: Trigger.SYSTEM
}
