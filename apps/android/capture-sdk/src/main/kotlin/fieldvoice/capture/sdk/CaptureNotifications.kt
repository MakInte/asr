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
import fieldvoice.capture.sdk.state.ShiftState

/**
 * The ongoing shift notification (08 §8.1 notes): channel `capture`, IMPORTANCE_LOW (earcons do the
 * sound), immutable action `PendingIntent`s into the service. Only the shift status is shown, never
 * content (10 §0 item 9). Live Update promotion while recording (F10) comes with T2.1.
 */
internal class CaptureNotifications(private val context: Context) {
    private val nm = context.getSystemService(NotificationManager::class.java)

    fun ensureChannel() {
        val ch = NotificationChannel(CHANNEL_CAPTURE, context.getString(R.string.fv_channel_capture), NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    fun build(state: ShiftState, wallNowMs: Long, monoNowNs: Long): Notification {
        val b = NotificationCompat.Builder(context, CHANNEL_CAPTURE)
            .setSmallIcon(R.drawable.fv_ic_capture)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        openApp()?.let(b::setContentIntent)
        when (state) {
            is ShiftState.Recording -> {
                b.setContentTitle(context.getString(R.string.fv_notif_recording))
                    .setUsesChronometer(true)
                    .setShowWhen(true)
                    .setWhen(wallNowMs - (monoNowNs - state.startedAt.value) / 1_000_000)
                    .addAction(0, context.getString(R.string.fv_action_stop_recording), action(CaptureIntents.ACTION_STOP_RECORDING))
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
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        nm.notify(NOTIFICATION_ID, n)
    }

    private fun action(a: String) = CaptureIntents.notificationAction(context, a)

    private fun openApp(): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        return PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val CHANNEL_CAPTURE = "capture"
        const val NOTIFICATION_ID = 0x0F17
    }
}
