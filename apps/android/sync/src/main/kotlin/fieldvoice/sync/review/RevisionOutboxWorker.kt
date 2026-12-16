package fieldvoice.sync.review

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
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import fieldvoice.core.security.isKeyLocked
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.RetryAfter
import fieldvoice.sync.result.AndroidReviewNotifier
import fieldvoice.sync.upload.QuietForeground
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** What [RevisionOutboxWorker] needs, registered once per process (`CaptureSdk.configure`). */
object RevisionWorkers {
    class Graph(val sender: RevisionSender, val scheduler: RevisionOutboxScheduler, val notifier: ConflictNotifier)

    /** Built lazily on the worker's thread (opening the encrypted database unwraps a Keystore key). */
    @Volatile var graph: (() -> Graph)? = null
}

/**
 * Schedules the outbox run (08 §3.5 table): one unique work, `revisions`, `CONNECTED`, exponential
 * backoff from 10 s. The worker reads the whole outbox, so one run serves every kick.
 *
 * - [kick]: a revision was written. `APPEND_OR_REPLACE`, so a run that is sending finishes and another
 *   follows. An urgent one (a confirm or escalation of an urgent report) is expedited and `REPLACE`s,
 *   so it never waits behind a backoff; a run cut mid-request is safe, since a resend is a replay.
 * - [later]: the server asked for a delay (`Retry-After`, clamped by [RetryAfter.delayMs]; the throttle
 *   counts as an attempt so the delay grows).
 * - [kickIfPending]: the sweep (08 §3.5 (e)) and startup: only when something is unsent. After a
 *   sign-in it replaces the run waiting out a backoff for the credential.
 */
class RevisionOutboxScheduler(
    private val workManager: () -> WorkManager,
    private val repo: () -> SessionRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun kick(expedited: Boolean, replace: Boolean = expedited) =
        workManager().enqueueUniqueWork(UNIQUE, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, request(expedited = expedited))

    fun later(delayMs: Long, throttled: Int = 0) =
        workManager().enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request(delayMs = delayMs, throttled = throttled))

    fun kickIfPending(replace: Boolean = false) {
        scope.launch { if (repo().pendingRevisions().isNotEmpty()) kick(expedited = false, replace = replace) }
    }

    companion object {
        const val UNIQUE = "revisions"
        const val TAG = "fv-revisions"
        const val BACKOFF_S = 10L
        /** Throttled answers (`Retry-After`) before this run: they count as attempts for the backoff. */
        const val KEY_THROTTLED = "throttled"

        fun forContext(context: Context, repo: () -> SessionRepository) =
            RevisionOutboxScheduler({ WorkManager.getInstance(context.applicationContext) }, repo)

        /** Expedited only without a delay: expedited work never waits. */
        fun request(delayMs: Long = 0, expedited: Boolean = false, throttled: Int = 0): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<RevisionOutboxWorker>()
                .setInputData(workDataOf(KEY_THROTTLED to throttled))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
                .addTag(TAG)
                .apply {
                    if (delayMs > 0) setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    else if (expedited) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
                .build()
    }
}

/**
 * `RevisionOutboxWorker` (08 §3.5, T4.5): one [RevisionSender.sendAll] run. Revisions are never given
 * up on: a transient failure or a missing sign-in retries with backoff (WorkManager's ceiling is 5 h),
 * and the sweep kicks it again. New conflicts are told to the user once per run.
 */
class RevisionOutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = RevisionWorkers.graph?.invoke() ?: return Result.retry()
        // Red team: hardened revisions an earlier process stored open only on an unlocked device; try later.
        val run = try {
            graph.sender.sendAll()
        } catch (e: Exception) {
            if (isKeyLocked(e)) return Result.retry() else throw e
        }
        if (run.conflicts > 0) graph.notifier.conflicts(run.conflicts)
        return when (val o = run.outcome) {
            OutboxRun.Outcome.Drained -> Result.success()
            is OutboxRun.Outcome.Retry -> {
                val after = o.afterMs
                if (after != null) {
                    val attempt = runAttemptCount + inputData.getInt(RevisionOutboxScheduler.KEY_THROTTLED, 0)
                    graph.scheduler.later(RetryAfter.delayMs(after, RevisionOutboxScheduler.BACKOFF_S * 1000, attempt), throttled = attempt + 1)
                    Result.success()
                } else {
                    Result.retry()
                }
            }
            OutboxRun.Outcome.WaitForSignIn -> Result.retry()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        QuietForeground.info(applicationContext, NOTIFICATION_ID, "Sending report reviews", android.R.drawable.stat_sys_upload)

    private companion object {
        const val NOTIFICATION_ID = 0x515A
    }
}

/** Tells the worker that a report changed on the server under their review (08 §6.5). Content-free. */
fun interface ConflictNotifier {
    fun conflicts(count: Int)
}

/**
 * "Your manager or the system updated this report" (08 §6.5): the user picks between their version and
 * the server's on the screen, so it is posted in a shift too (the voice review can't settle it).
 * Channel `review`, private on the lock screen with the generic public version (04 §2.2), like
 * [AndroidReviewNotifier]. The tap opens the app; it never picks for the user.
 */
class AndroidConflictNotifier(private val context: Context) : ConflictNotifier {
    @SuppressLint("MissingPermission")
    override fun conflicts(count: Int) {
        if (count <= 0) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(AndroidReviewNotifier.CHANNEL, "Reports to review", NotificationManager.IMPORTANCE_HIGH))
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val tap = launch?.let { PendingIntent.getActivity(context, REQUEST_CODE, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val n = NotificationCompat.Builder(context, AndroidReviewNotifier.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(TITLE)
            .setContentText(TEXT)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, AndroidReviewNotifier.CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(AndroidReviewNotifier.PUBLIC_TITLE)
                    .build(),
            )
            .apply { tap?.let { setContentIntent(it) } }
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
            // Revoked between the check and the post: the home screen lists the conflict.
        }
    }

    companion object {
        const val TITLE = "Your manager or the system updated this report"
        const val TEXT = "Check both versions and pick one."
        const val NOTIFICATION_ID = 0x515B
        private const val REQUEST_CODE = 0x515B
    }
}
