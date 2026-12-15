package fieldvoice.app.fieldcrew.auth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import fieldvoice.app.fieldcrew.R

/**
 * The "Sign in again" notice (08 §3.5: 401 → refresh → notice; queued work stays queued). One notification,
 * replaced rather than stacked; tapping it opens [SignInActivity] through an immutable PendingIntent. No
 * user name or account detail in its text (08 §10 logging rules).
 */
object SignInNotifier {
    private const val CHANNEL = "account"
    private const val ID = 0x5157 // "SI"

    fun post(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.auth_channel_name), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, SignInActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle(context.getString(R.string.auth_sign_in_again))
            .setContentText(context.getString(R.string.auth_sign_in_again_text))
            .setContentIntent(open)
            .setAutoCancel(true)
            // Lock screen (10 §2.6, SEC-13, T2.10): generic public version only.
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setContentTitle(context.getString(R.string.auth_public_title))
                    .setContentText(context.getString(R.string.auth_public_text))
                    .build(),
            )
            .build()
        // Without POST_NOTIFICATIONS this is dropped; onboarding requires it before a shift (F7).
        runCatching { nm.notify(ID, n) }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }
}
