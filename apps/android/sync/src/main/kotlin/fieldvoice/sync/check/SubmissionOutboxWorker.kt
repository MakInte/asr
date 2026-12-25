package fieldvoice.sync.check

import android.content.Context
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
import fieldvoice.sync.review.OutboxRun
import fieldvoice.sync.upload.QuietForeground
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** What [SubmissionOutboxWorker] needs, registered once per process (`CaptureSdk.configure`). */
object CheckWorkers {
    class Graph(val sender: SubmissionSender, val scheduler: SubmissionScheduler)

    /** Built lazily on the worker's thread (opening the encrypted database unwraps a Keystore key). */
    @Volatile var graph: (() -> Graph)? = null
}

/**
 * Schedules the transcript-check outbox run (T7.6), as [fieldvoice.sync.review.RevisionOutboxScheduler]
 * does the revisions: one unique work, `checks`, `CONNECTED`, exponential backoff from 10 s; one run
 * sends every waiting check.
 *
 * - [kick]: a check was submitted. Expedited and `REPLACE`: the report waits for it on the server, and a
 *   run cut mid-request is safe (a resend is a replay).
 * - [later]: `Retry-After`, or a kept photo still uploading.
 * - [kickIfPending]: the sweep and startup, only when a check is unsent.
 */
class SubmissionScheduler(
    private val workManager: () -> WorkManager,
    private val repo: () -> SessionRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun kick(expedited: Boolean = true, replace: Boolean = expedited) =
        workManager().enqueueUniqueWork(UNIQUE, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, request(expedited = expedited))

    fun later(delayMs: Long, throttled: Int = 0) =
        workManager().enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request(delayMs = delayMs, throttled = throttled))

    fun kickIfPending(replace: Boolean = false) {
        scope.launch { if (runCatching { repo().pendingChecks() }.getOrNull()?.isNotEmpty() != false) kick(expedited = false, replace = replace) }
    }

    companion object {
        const val UNIQUE = "checks"
        const val TAG = "fv-checks"
        const val BACKOFF_S = 10L
        const val KEY_THROTTLED = "throttled"

        fun forContext(context: Context, repo: () -> SessionRepository) =
            SubmissionScheduler({ WorkManager.getInstance(context.applicationContext) }, repo)

        /** Expedited only without a delay: expedited work never waits. */
        fun request(delayMs: Long = 0, expedited: Boolean = false, throttled: Int = 0): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<SubmissionOutboxWorker>()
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
 * `SubmissionOutboxWorker` (T7.6): one [SubmissionSender.sendAll] run. A check is never given up on for a
 * transient reason: retries back off (WorkManager's ceiling is 5 h) and the sweep kicks it again. Past the
 * server's wait the server answers 409 and the check settles as EXPIRED.
 */
class SubmissionOutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = CheckWorkers.graph?.invoke() ?: return Result.retry()
        val run = try {
            graph.sender.sendAll()
        } catch (e: Exception) {
            if (isKeyLocked(e)) return Result.retry() else throw e
        }
        return when (val o = run.outcome) {
            OutboxRun.Outcome.Drained -> Result.success()
            is OutboxRun.Outcome.Retry -> {
                val after = o.afterMs
                if (after != null) {
                    val attempt = runAttemptCount + inputData.getInt(SubmissionScheduler.KEY_THROTTLED, 0)
                    graph.scheduler.later(RetryAfter.delayMs(after, SubmissionScheduler.BACKOFF_S * 1000, attempt), throttled = attempt + 1)
                    Result.success()
                } else {
                    Result.retry()
                }
            }
            OutboxRun.Outcome.WaitForSignIn -> Result.retry()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        QuietForeground.info(applicationContext, NOTIFICATION_ID, "Sending checked transcripts", android.R.drawable.stat_sys_upload)

    private companion object {
        const val NOTIFICATION_ID = 0x515C
    }
}
