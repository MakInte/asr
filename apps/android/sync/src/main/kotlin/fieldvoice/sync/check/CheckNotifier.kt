package fieldvoice.sync.check

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import fieldvoice.sync.result.AndroidReviewNotifier

/** Tells the scouter a transcript waits for their check (T7.6). Content-free: no words, no place. */
fun interface CheckNotifier {
    fun transcriptReady(sid: String)

    companion object {
        val NONE = CheckNotifier { }
    }
}

/**
 * "Transcript ready" (T7.6). Unlike a report, a check is announced in a shift too: the scouter is on
 * patrol when it arrives. While the vehicle is moving ([moving]) it says "check when parked", and the
 * voice path may read it out instead; the screen never shows the editor while moving.
 *
 * Channel `review`, private on the lock screen with the generic public version, like
 * [AndroidReviewNotifier]. The tap opens the app at the check ([EXTRA_CHECK] names the Session).
 */
class AndroidCheckNotifier(private val context: Context, private val moving: () -> Boolean) : CheckNotifier {
    @SuppressLint("MissingPermission")
    override fun transcriptReady(sid: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(AndroidReviewNotifier.CHANNEL, "Reports to review", NotificationManager.IMPORTANCE_HIGH))
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            ?.putExtra(EXTRA_CHECK, sid)
        val tap = launch?.let { PendingIntent.getActivity(context, REQUEST_CODE, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val n = NotificationCompat.Builder(context, AndroidReviewNotifier.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title(moving()))
            .setContentText(TEXT)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, AndroidReviewNotifier.CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(PUBLIC_TITLE)
                    .build(),
            )
            .apply { tap?.let { setContentIntent(it) } }
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
            // Revoked between the check and the post: the queue shows the check.
        }
    }

    companion object {
        const val EXTRA_CHECK = "fieldvoice.check_session"
        const val PUBLIC_TITLE = "Transcript ready"
        const val TEXT = "Check the words before the report is made."
        const val NOTIFICATION_ID = 0x515D
        private const val REQUEST_CODE = 0x515D

        fun title(moving: Boolean) = if (moving) "Transcript ready — check when parked" else "Transcript ready — check it now"
    }
}
