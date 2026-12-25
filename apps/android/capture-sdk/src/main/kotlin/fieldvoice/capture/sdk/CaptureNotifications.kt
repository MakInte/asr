package fieldvoice.capture.sdk

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import fieldvoice.capture.sdk.runtime.RecoveryAlert
import fieldvoice.capture.sdk.state.AlertKind
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.PauseReason

/**
 * The ongoing shift notification (08 §8.1 notes): channel `capture`, IMPORTANCE_LOW (earcons do the
 * sound), immutable action `PendingIntent`s into the service. Only the shift status is shown, never
 * content (10 §0 item 9). While Recording, and only then, it asks to be a Live Update (F10, T3.4): a status
 * chip with the recording's chronometer. Shift-long listening, Closing and Paused stay ordinary.
 * Also the high-importance `alerts` channel: recovery (T2.9), in-shift alerts and the restart prompt.
 *
 * Lock screen (10 §2.6, SEC-13, T2.10): the ongoing shift notification is `VISIBILITY_PUBLIC`
 * because its text is a fixed status ("Recording", "Listening paused") and its Stop actions must work
 * from the lock screen (08 §8.2 rationale); a public version would drop the actions. The actions that
 * turn the microphone on or change what is captured (Record, Resume, Mark urgent, Pause) require the
 * device to be unlocked first ([guarded], `setAuthenticationRequired`, API 31+), so someone holding a
 * locked phone can't start a recording or tamper with one. Stop recording and Stop shift stay
 * one-tap from the lock screen on purpose: a worker must always be able to stop the mic. Every alert is
 * `VISIBILITY_PRIVATE` with a generic public version ([publicVersion]): title and "Unlock to see details".
 */
internal class CaptureNotifications(private val context: Context) {
    private val nm = context.getSystemService(NotificationManager::class.java)

    fun ensureChannel() {
        val ch = NotificationChannel(CHANNEL_CAPTURE, context.getString(R.string.fv_channel_capture), NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    /**
     * [compact]: the re-post after the worker swiped the notification away (F6, 08 §2.5 E13): the status
     * line and Stop shift only. Every version carries the delete intent that reports a swipe.
     */
    fun build(model: CaptureModel, wallNowMs: Long, monoNowNs: Long, compact: Boolean = false): Notification {
        val b = NotificationCompat.Builder(context, CHANNEL_CAPTURE)
            .setSmallIcon(R.drawable.fv_ic_capture)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setDeleteIntent(action(CaptureIntents.ACTION_NOTIFICATION_DISMISSED))
            .setColor(context.getColor(R.color.fv_notif_accent))
        openApp()?.let(b::setContentIntent)
        if (compact) {
            val title = when (model.state) {
                is CaptureState.Recording, is CaptureState.Closing -> R.string.fv_notif_recording
                is CaptureState.Paused -> R.string.fv_notif_paused
                else -> R.string.fv_notif_shift_on
            }
            if (title == R.string.fv_notif_recording) {
                b.setSmallIcon(R.drawable.fv_ic_recording).setColor(context.getColor(R.color.fv_notif_recording))
            }
            return b.setContentTitle(context.getString(title)).setShowWhen(false)
                .addAction(0, context.getString(R.string.fv_action_stop_shift), action(CaptureIntents.ACTION_STOP_SHIFT))
                .build()
        }
        val recording = when (val s = model.state) {
            is CaptureState.Recording -> s
            is CaptureState.Closing -> s.rec
            else -> null
        }
        when {
            recording != null -> {
                b.setContentTitle(context.getString(R.string.fv_notif_recording))
                    .setSmallIcon(R.drawable.fv_ic_recording)
                    .setColor(context.getColor(R.color.fv_notif_recording))
                    // F10: an activity "actively in progress, with a distinct start and end". Ongoing, titled,
                    // not colorized, no RemoteViews, channel LOW (not MIN): promotable. The system ignores
                    // the request without POST_PROMOTED_NOTIFICATIONS or when the user turned it off.
                    .setRequestPromotedOngoing(model.state is CaptureState.Recording)
                    .setUsesChronometer(true)
                    .setShowWhen(true)
                    .setWhen(wallNowMs - (monoNowNs - recording.startedAt.value) / 1_000_000)
                    .addAction(0, context.getString(R.string.fv_action_stop_recording), action(CaptureIntents.ACTION_STOP_RECORDING))
                // T3.6: the urgent hint from the shade; once set it says so instead (the upload is under way).
                if (recording.urgentHint) b.setContentText(context.getString(R.string.fv_notif_urgent_text))
                else if (model.state is CaptureState.Recording) b.addAction(guarded(CaptureIntents.ACTION_URGENT, R.string.fv_action_mark_urgent))
                b.addAction(0, context.getString(R.string.fv_action_stop_shift), action(CaptureIntents.ACTION_STOP_SHIFT))
            }
            model.state is CaptureState.Paused -> {
                val p = model.state as CaptureState.Paused
                b.setContentTitle(context.getString(R.string.fv_notif_paused))
                    .setShowWhen(false)
                pausedText(p, wallNowMs, monoNowNs)?.let(b::setContentText)
                // A user pause or a mic fault resumes on a tap; the others resume by themselves (T3.5).
                if (p.reason is PauseReason.User || p.reason is PauseReason.AudioFault) {
                    b.addAction(guarded(CaptureIntents.ACTION_RESUME, R.string.fv_action_resume))
                }
                b.addAction(guarded(CaptureIntents.ACTION_RECORD, R.string.fv_action_record))
                    .addAction(0, context.getString(R.string.fv_action_stop_shift), action(CaptureIntents.ACTION_STOP_SHIFT))
            }
            else -> {
                b.setContentTitle(context.getString(R.string.fv_notif_shift_on))
                    .setContentText(context.getString(R.string.fv_notif_shift_on_text))
                    .setShowWhen(false)
                    .addAction(guarded(CaptureIntents.ACTION_RECORD, R.string.fv_action_record))
                    .addAction(guarded(CaptureIntents.ACTION_PAUSE, R.string.fv_action_pause))
                    .addAction(0, context.getString(R.string.fv_action_stop_shift), action(CaptureIntents.ACTION_STOP_SHIFT))
            }
        }
        return b.build()
    }

    /** Why listening is paused, and until when (04 §2.5: "PAUSED · resumes 11:45"). */
    private fun pausedText(p: CaptureState.Paused, wallNowMs: Long, monoNowNs: Long): String? = when (val r = p.reason) {
        is PauseReason.User -> p.resumeAt?.let {
            val at = wallNowMs + (it.value - monoNowNs) / 1_000_000
            context.getString(R.string.fv_notif_paused_until, android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(at)))
        }
        PauseReason.PhoneCall -> context.getString(R.string.fv_notif_paused_call)
        PauseReason.MicInUseByOtherApp -> context.getString(R.string.fv_notif_paused_mic_in_use)
        PauseReason.MicBlocked -> context.getString(R.string.fv_notif_paused_mic_blocked)
        else -> if (r is PauseReason.AudioFault) context.getString(R.string.fv_notif_paused_fault) else null
    }

    /** Updates the posted notification (the FGS itself doesn't need the permission, F7). */
    fun update(n: Notification) {
        if (!canPost()) return
        nm.notify(NOTIFICATION_ID, n)
    }

    /**
     * "Shift interrupted by restart — tap to start" (08 E15, F12). The tap opens the visible trampoline,
     * which starts the shift; nothing here starts capture. Returns false if notifications are off.
     */
    fun postStartShiftPrompt(): Boolean {
        if (!canPost()) return false
        ensureAlertsChannel()
        val tap = CaptureIntents.trampolinePendingIntent(context, fieldvoice.core.model.session.Trigger.NOTIFICATION)
        val n = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.fv_ic_capture)
            .setContentTitle(context.getString(R.string.fv_prompt_restart_title))
            .setContentText(context.getString(R.string.fv_prompt_restart_text))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .lockScreenPrivate(CHANNEL_ALERTS)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .addAction(0, context.getString(R.string.fv_action_start_shift), tap)
            .build()
        nm.notify(PROMPT_ID, n)
        return true
    }

    /**
     * The recovery notification (08 §2.6 step 4). TAP_TO_RESUME and RECORDING_INTERRUPTED open the visible
     * trampoline (a notification tap may start the microphone FGS, F11); PERMISSION_LOST opens the app;
     * RESTART is [postStartShiftPrompt]. Returns false if notifications are off (E12: the app shows it).
     */
    fun postRecoveryAlert(alert: RecoveryAlert, savedAudioMs: Long?): Boolean {
        if (alert == RecoveryAlert.RESTART) return postStartShiftPrompt()
        if (!canPost()) return false
        ensureAlertsChannel()
        val resume = CaptureIntents.trampolinePendingIntent(context, fieldvoice.core.model.session.Trigger.NOTIFICATION)
        val b = alertBuilder()
        when (alert) {
            RecoveryAlert.TAP_TO_RESUME -> b.setContentTitle(context.getString(R.string.fv_alert_tap_to_resume_title))
                .setContentText(context.getString(R.string.fv_alert_tap_to_resume_text))
                .setContentIntent(resume)
                .addAction(0, context.getString(R.string.fv_action_start_shift), resume)
            RecoveryAlert.RECORDING_INTERRUPTED -> b.setContentTitle(
                savedAudioMs?.let { context.getString(R.string.fv_alert_recording_interrupted_saved, duration(it)) }
                    ?: context.getString(R.string.fv_alert_recording_interrupted),
            )
                .setContentText(context.getString(R.string.fv_alert_resume_listening))
                .setContentIntent(resume)
                .addAction(0, context.getString(R.string.fv_action_start_shift), resume)
            RecoveryAlert.PERMISSION_LOST -> b.setContentTitle(context.getString(R.string.fv_alert_permission_lost_title))
                .setContentText(context.getString(R.string.fv_alert_permission_lost_text))
                .also { n -> openApp()?.let(n::setContentIntent) }
            RecoveryAlert.RESTART -> error("handled above")
        }
        nm.notify(ALERT_ID, b.build())
        return true
    }

    /**
     * An `Alert` effect while the shift runs (08 §2.1 `AlertKind`). The tap opens the app, where the shift
     * is still running; [cancel] takes the alert down. Returns false if it could not be shown.
     */
    fun postShiftAlert(kind: AlertKind, cancel: Boolean): Boolean {
        if (cancel) {
            nm.cancel(ALERT_ID)
            return true
        }
        if (!canPost()) return false
        ensureAlertsChannel()
        val title = when (kind) {
            AlertKind.TAP_TO_RESUME -> R.string.fv_alert_paused_title
            AlertKind.RECORDING_INTERRUPTED -> R.string.fv_alert_recording_interrupted
            AlertKind.MIC_BLOCKED -> R.string.fv_alert_mic_blocked
            AlertKind.MIC_IN_USE -> R.string.fv_alert_mic_in_use
            AlertKind.PERMISSION_LOST -> R.string.fv_alert_permission_lost_title
            AlertKind.STORAGE_FULL -> R.string.fv_alert_storage_full
            AlertKind.LOW_BATTERY -> R.string.fv_alert_low_battery
            AlertKind.START_FAILED -> R.string.fv_alert_start_failed
            AlertKind.SAVE_FAILED -> R.string.fv_alert_save_failed
        }
        val b = alertBuilder().setContentTitle(context.getString(title)).setContentText(context.getString(R.string.fv_alert_open_app))
        openApp()?.let(b::setContentIntent)
        nm.notify(ALERT_ID, b.build())
        return true
    }

    private fun alertBuilder() = NotificationCompat.Builder(context, CHANNEL_ALERTS)
        .setSmallIcon(R.drawable.fv_ic_capture)
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .lockScreenPrivate(CHANNEL_ALERTS)
        .setAutoCancel(true)

    /** Content after unlock only; the lock screen gets [publicVersion]. */
    private fun NotificationCompat.Builder.lockScreenPrivate(channel: String) =
        setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(publicVersion(channel))

    /** What a locked phone shows for an alert: the app name and "Unlock to see details", nothing else. */
    internal fun publicVersion(channel: String): Notification = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.fv_ic_capture)
        .setContentTitle(context.getString(R.string.fv_notif_public_title))
        .setContentText(context.getString(R.string.fv_notif_public_text))
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .build()

    private fun ensureAlertsChannel() {
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, context.getString(R.string.fv_channel_alerts), NotificationManager.IMPORTANCE_HIGH))
    }

    private fun duration(ms: Long): String {
        val s = (ms + 500) / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun canPost(): Boolean =
        (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            nm.areNotificationsEnabled()

    private fun action(a: String) = CaptureIntents.notificationAction(context, a)

    /** An action the system runs only after the user unlocks the device (API 31+; older releases ignore it). */
    private fun guarded(a: String, title: Int): NotificationCompat.Action =
        NotificationCompat.Action.Builder(0, context.getString(title), action(a))
            .setAuthenticationRequired(true)
            .build()

    private fun openApp(): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        return PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val CHANNEL_CAPTURE = "capture"
        const val NOTIFICATION_ID = 0x0F17
        const val CHANNEL_ALERTS = "alerts"
        const val PROMPT_ID = 0x0F18
        /** "Tap to resume", "Recording interrupted" and in-shift alerts (one at a time). */
        const val ALERT_ID = 0x0F19
    }
}
