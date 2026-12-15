package fieldvoice.sync.upload

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo

/**
 * The `ForegroundInfo` of our expedited workers (08 §3.5 notes): before Android 12 WorkManager runs
 * expedited work as a foreground service, so it needs one; a quiet notification, no service type, and we
 * never call setForeground() ourselves. On 31+ the work is an expedited job and this is unused.
 */
internal object QuietForeground {
    private const val CHANNEL = "uploads"
    private const val PUBLIC_TITLE = "FieldVoice"

    fun info(context: Context, notificationId: Int, title: String, icon: Int = android.R.drawable.stat_sys_upload): ForegroundInfo {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Uploads", NotificationManager.IMPORTANCE_MIN))
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setOngoing(true)
            .setSilent(true)
            // Lock screen (10 §2.6, SEC-13, T2.10): private, with a generic public version.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(icon)
                    .setContentTitle(PUBLIC_TITLE)
                    .setSilent(true)
                    .build(),
            )
            .build()
        return ForegroundInfo(notificationId, n)
    }
}
