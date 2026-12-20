package fieldvoice.sync.result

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

/** Tells the worker that reports wait for review. Content-free (10 §2.6): no type, place or text. */
fun interface ReviewNotifier {
    fun reportsReady(count: Int)
}

/**
 * The "Report ready" notification of 08 §6.6, built locally after the authenticated fetch (10 §7.4).
 * Posted only when no shift runs ([inShift] false): in a shift the voice review takes it (T4.3).
 * Channel `review` (high importance), private on the lock screen with a generic public version (04 §2.2).
 * The tap opens the app's launcher activity; it never confirms anything.
 */
class AndroidReviewNotifier(private val context: Context, private val inShift: () -> Boolean) : ReviewNotifier {
    // The host app declares POST_NOTIFICATIONS (this library doesn't); it is checked below and a revocation
    // between the check and the post is caught.
    @SuppressLint("MissingPermission")
    override fun reportsReady(count: Int) {
        if (inShift() || count <= 0) return
        // ContextCompat answers for POST_NOTIFICATIONS below API 33 too (from whether notifications are enabled).
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reports to review", NotificationManager.IMPORTANCE_HIGH))
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val tap = launch?.let { PendingIntent.getActivity(context, REQUEST_CODE, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val title = if (count == 1) "Report ready for review" else "$count reports ready for review"
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(PUBLIC_TITLE)
                    .build(),
            )
            .apply { tap?.let { setContentIntent(it) } }
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
            // Notifications revoked between the check and the post: the queue screen shows the report.
        }
    }

    companion object {
        const val CHANNEL = "review"
        const val PUBLIC_TITLE = "Report needs review"
        const val NOTIFICATION_ID = 0x5159
        private const val REQUEST_CODE = 0x5159
    }
}
