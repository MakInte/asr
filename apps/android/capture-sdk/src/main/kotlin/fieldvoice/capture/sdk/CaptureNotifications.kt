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
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState

/**
 * The ongoing shift notification (08 §8.1 notes): channel `capture`, IMPORTANCE_LOW (earcons do the
 * sound), immutable action `PendingIntent`s into the service. Only the shift status is shown, never
 * content (10 §0 item 9). Live Update promotion while recording (F10) is still to come.
 */
internal class CaptureNotifications(private val context: Context) {
    private val nm = context.getSystemService(NotificationManager::class.java)

    fun ensureChannel() {
        val ch = NotificationChannel(CHANNEL_CAPTURE, context.getString(R.string.fv_channel_capture), NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    fun build(model: CaptureModel, wallNowMs: Long, monoNowNs: Long): Notification {
        val b = NotificationCompat.Builder(context, CHANNEL_CAPTURE)
            .setSmallIcon(R.drawable.fv_ic_capture)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        openApp()?.let(b::setContentIntent)
        val recording = when (val s = model.state) {
            is CaptureState.Recording -> s
            is CaptureState.Closing -> s.rec
            else -> null
        }
        when {
            recording != null -> {
                b.setContentTitle(context.getString(R.string.fv_notif_recording))
                    .setUsesChronometer(true)
                    .setShowWhen(true)
                    .setWhen(wallNowMs - (monoNowNs - recording.startedAt.value) / 1_000_000)
                    .addAction(0, context.getString(R.string.fv_action_stop_recording), action(CaptureIntents.ACTION_STOP_RECORDING))
                    .addAction(0, context.getString(R.string.fv_action_stop_shift), action(CaptureIntents.ACTION_STOP_SHIFT))
            }
            model.state is CaptureState.Paused -> {
                b.setContentTitle(context.getString(R.string.fv_notif_paused))
                    .setShowWhen(false)
                    .addAction(0, context.getString(R.string.fv_action_record), action(CaptureIntents.ACTION_RECORD))
                    .addAction(0, context.getString(R.string.fv_action_stop_shift), action(CaptureIntents.ACTION_STOP_SHIFT))
            }
            else -> {
                b.setContentTitle(context.getString(R.string.fv_notif_shift_on))
                    .setContentText(context.getString(R.string.fv_notif_shift_on_text))
                    .setShowWhen(false)
                    .addAction(0, context.getString(R.string.fv_action_record), action(CaptureIntents.ACTION_RECORD))
                    .addAction(0, context.getString(R.string.fv_action_stop_shift), action(CaptureIntents.ACTION_STOP_SHIFT))
            }
        }
        return b.build()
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
        val ch = NotificationChannel(CHANNEL_ALERTS, context.getString(R.string.fv_channel_alerts), NotificationManager.IMPORTANCE_HIGH)
        nm.createNotificationChannel(ch)
        val tap = CaptureIntents.trampolinePendingIntent(context, fieldvoice.core.model.session.Trigger.NOTIFICATION)
        val n = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.fv_ic_capture)
            .setContentTitle(context.getString(R.string.fv_prompt_restart_title))
            .setContentText(context.getString(R.string.fv_prompt_restart_text))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .addAction(0, context.getString(R.string.fv_action_start_shift), tap)
            .build()
        nm.notify(PROMPT_ID, n)
        return true
    }

    private fun canPost(): Boolean =
        (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            nm.areNotificationsEnabled()

    private fun action(a: String) = CaptureIntents.notificationAction(context, a)

    private fun openApp(): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        return PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val CHANNEL_CAPTURE = "capture"
        const val NOTIFICATION_ID = 0x0F17
        const val CHANNEL_ALERTS = "alerts"
        const val PROMPT_ID = 0x0F18
    }
}
