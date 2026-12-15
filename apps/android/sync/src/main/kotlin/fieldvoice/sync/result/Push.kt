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
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.TimeUnit

/**
 * FCM data messages (08 §6.6 as narrowed by 10 §0.8 and §7.4, T4.2). The server sends only
 * `{"t": "sync", "v": "1"}` (`schemas/openapi.yaml` `PushMessage`): the handler fetches over the
 * authenticated API and does nothing else. Anything else is ignored. It never starts capture, the service
 * or an activity, and does no network I/O inline (FCM gives a handler only seconds, F9): it enqueues work.
 *
 * Kept free of Firebase types so it runs in JVM tests; the app's `FirebaseMessagingService` calls it.
 */
class PushHandler(
    private val results: () -> ResultFetchScheduler?,
    private val tokens: () -> PushTokenRegistrar?,
) {
    /** True if [data] was the sync message. [highPriority] (FCM's delivered priority) makes the fetch expedited (F9). */
    fun onMessage(data: Map<String, String>, highPriority: Boolean): Boolean {
        if (data[KEY_TYPE] != SYNC) return false
        results()?.syncAll(expedited = highPriority, includeReviewing = true) ?: return false
        return true
    }

    /** FCM issued a new registration token: store it and register it with the server. */
    fun onNewToken(token: String) {
        tokens()?.onNewToken(token)
    }

    companion object {
        const val KEY_TYPE = "t"
        const val SYNC = "sync"
    }
}

/**
 * The FCM token's way to the server (08 §6.6 `PushTokenWorker`, 10 §7.4): stored in Room (encrypted,
 * excluded from backup), sent with the **read** credential to `PUT /devices/{id}/push-token` once the
 * device is registered. [kick] after registration or sign-in sends one that is still unacknowledged.
 * Not wired yet: deleting the token on sign-out or wipe (sign-out with purge isn't wired, T2.5).
 */
class PushTokenRegistrar(
    private val repo: SessionRepository,
    private val workManager: () -> WorkManager,
    private val client: () -> ReadClient?,
    private val deviceId: () -> String?,
    private val log: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun onNewToken(token: String) {
        scope.launch { if (repo.savePushToken(token)) kick() }
    }

    fun kick() {
        workManager().enqueueUniqueWork(
            UNIQUE, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<PushTokenWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
                .build(),
        )
    }

    /** One attempt. True when done (sent, nothing to send, or not sendable until [kick]); false to retry. */
    suspend fun registerOnce(): Boolean {
        val row = repo.pushToken() ?: return true
        if (row.serverAck) return true
        val device = deviceId() ?: return true // not registered yet: enrolment kicks again
        val api = client() ?: return true // signed out: sign-in kicks again
        return when (val r = runInterruptible(Dispatchers.IO) { api.putPushToken(device, row.token) }) {
            is ApiResult.Ok -> {
                repo.markPushTokenAcked(row.token)
                true
            }
            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> true
            is ApiFailure.Network -> false
            is ApiFailure.BadResponse -> false
            is ApiFailure.Http -> if (r.retryable) {
                false
            } else {
                log("push token refused: http ${r.status} ${r.problem?.code.orEmpty()}")
                true
            }
        }
    }

    companion object {
        const val UNIQUE = "push-token"
        const val BACKOFF_S = 60L
    }
}

/** `PushTokenWorker` (08 §3.5): `push-token`, `REPLACE`, `CONNECTED`, exponential backoff from 60 s. */
class PushTokenWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = ResultWorkers.graph?.invoke() ?: return Result.retry()
        return if (graph.tokens.registerOnce()) Result.success() else Result.retry()
    }
}

/** Tells the worker that reports wait for review. Content-free (10 §2.6): no type, place or text. */
fun interface ReviewNotifier {
    fun reportsReady(count: Int)
}

/**
 * The "Report ready" notification of 08 §6.6, built locally after the authenticated fetch (10 §7.4).
 * It also keeps a high-priority push legitimate (F9: FCM lowers high-priority messages that show
 * nothing). Posted only when no shift runs ([inShift] false): in a shift the voice review takes it (T4.3).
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
