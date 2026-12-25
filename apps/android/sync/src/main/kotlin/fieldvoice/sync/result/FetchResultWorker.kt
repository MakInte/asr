package fieldvoice.sync.result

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
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.RetryAfter
import fieldvoice.sync.check.CheckNotifier
import fieldvoice.sync.upload.QuietForeground
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * What the result workers need, registered once per process (`CaptureSdk.configure`).
 * WorkManager's default factory creates the workers, so they look it up here.
 */
object ResultWorkers {
    class Graph(
        val fetcher: ResultFetcher,
        val scheduler: ResultFetchScheduler,
        val notifier: ReviewNotifier,
        /** "Transcript ready" (Rscribe T7.6). */
        val checks: CheckNotifier = CheckNotifier.NONE,
    )

    /** Built lazily on the worker's thread (opening the encrypted database unwraps a Keystore key). */
    @Volatile var graph: (() -> Graph)? = null
}

/**
 * Schedules result fetches (08 §3.5 table): one unique work per Session, `fetch-<sid>`, `CONNECTED`,
 * exponential backoff from 20 s, given up after [FetchResultWorker.MAX_ATTEMPTS] (the sweep and the next
 * stream event start it again).
 *
 * - [afterUpload]: the commit succeeded; first fetch after the server's poll delay. `KEEP`, so a stream event that
 *   arrived first isn't pushed back.
 * - [now]: a stream event (expedited when it says a review waits) or a manual refresh. `REPLACE`: the
 *   newer trigger wins, also over a delayed poll.
 * - [poll]: not ready yet; the worker appends its own next run (`APPEND_OR_REPLACE`, so it never cancels
 *   itself).
 * - [syncAll]: a stream event carries no ids (10 §0.8), so it fetches every Session a result can still change;
 *   the sweep only those still waiting, without disturbing scheduled polls.
 */
class ResultFetchScheduler(
    private val workManager: () -> WorkManager,
    private val repo: SessionRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun afterUpload(sid: String, delayMs: Long = FIRST_FETCH_DELAY_MS) =
        enqueue(sid, ExistingWorkPolicy.KEEP, request(sid, delayMs = delayMs))

    fun now(sid: String, expedited: Boolean, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) =
        enqueue(sid, policy, request(sid, expedited = expedited))

    fun poll(sid: String, delayMs: Long, polls: Int, attempts: Int = 0) =
        enqueue(sid, ExistingWorkPolicy.APPEND_OR_REPLACE, request(sid, delayMs = delayMs, polls = polls, attempts = attempts))

    /**
     * [includeReviewing]: also Sessions whose report is fetched but not done (an event may mean a supervisor
     * changed it). Without it only Sessions still waiting for a result, and existing work is kept (sweep).
     */
    fun syncAll(expedited: Boolean, includeReviewing: Boolean) {
        scope.launch {
            val rows = repo.fetchable().filter { includeReviewing || it.status == SessionStatus.UPLOADED }
            val policy = if (includeReviewing) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            rows.forEach { now(it.id, expedited, policy) }
        }
    }

    private fun enqueue(sid: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest) {
        workManager().enqueueUniqueWork(uniqueName(sid), policy, request)
    }

    companion object {
        const val KEY_SID = "sid"
        const val KEY_POLLS = "polls"
        /** Attempts spent by earlier runs (a throttled answer is an attempt), added to `runAttemptCount`. */
        const val KEY_ATTEMPTS = "attempts"
        const val TAG = "fv-fetch"
        const val BACKOFF_S = 20L

        /** First fetch after the commit when the server gave no poll delay (08 §3.5: `poll_after_s`, 20 s). */
        const val FIRST_FETCH_DELAY_MS = 20_000L

        fun uniqueName(sid: String) = "fetch-$sid"

        fun forContext(context: Context, repo: SessionRepository) =
            ResultFetchScheduler({ WorkManager.getInstance(context.applicationContext) }, repo)

        /** Expedited only without a delay: expedited work never waits. */
        fun request(sid: String, delayMs: Long = 0, expedited: Boolean = false, polls: Int = 0, attempts: Int = 0): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<FetchResultWorker>()
                .setInputData(workDataOf(KEY_SID to sid, KEY_POLLS to polls, KEY_ATTEMPTS to attempts))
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
 * `FetchResultWorker` (08 §3.5, T4.2): `GET /sessions/{sid}/result` into Room. Never starts capture and
 * never shows report content: a new report that waits for review gets a content-free notification
 * ([ReviewNotifier]) only when no shift is running.
 *
 * Not ready → the next poll is appended with the server's delay, doubling per poll up to 15 min, for at
 * most [MAX_POLLS] polls. Transient errors → backoff (or the `Retry-After`, clamped by
 * [RetryAfter.delayMs] and spending an attempt); no credential → backoff until it gives up after
 * [MAX_ATTEMPTS] (sign-in, the sweep or a stream event restart it).
 */
class FetchResultWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val sid = inputData.getString(ResultFetchScheduler.KEY_SID) ?: return Result.failure()
        val polls = inputData.getInt(ResultFetchScheduler.KEY_POLLS, 0)
        val spent = runAttemptCount + inputData.getInt(ResultFetchScheduler.KEY_ATTEMPTS, 0)
        if (spent >= MAX_ATTEMPTS) return Result.success()
        val graph = ResultWorkers.graph?.invoke() ?: return Result.retry()
        return when (val out = graph.fetcher.fetchOnce(sid)) {
            is FetchOutcome.Stored -> {
                if (out.needReview.isNotEmpty()) graph.notifier.reportsReady(out.needReview.size)
                if (out.newCheck) graph.checks.transcriptReady(sid)
                Result.success()
            }
            is FetchOutcome.NotReady -> {
                if (out.newCheck) graph.checks.transcriptReady(sid)
                if (polls < MAX_POLLS) graph.scheduler.poll(sid, pollDelayMs(out.pollAfterMs, polls), polls + 1)
                Result.success()
            }
            is FetchOutcome.Retry -> {
                val after = out.afterMs
                if (after != null) {
                    val delay = RetryAfter.delayMs(after, ResultFetchScheduler.BACKOFF_S * 1000, spent)
                    graph.scheduler.poll(sid, delay, polls, attempts = spent + 1)
                    Result.success()
                } else {
                    Result.retry()
                }
            }
            FetchOutcome.WaitForSignIn -> Result.retry()
            is FetchOutcome.Gone -> Result.success()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        QuietForeground.info(applicationContext, NOTIFICATION_ID, "Fetching field reports", android.R.drawable.stat_sys_download)

    companion object {
        /** 08 §3.5: give up after 8 attempts; the sweep and the next stream event start it again. */
        const val MAX_ATTEMPTS = 8
        const val MAX_POLLS = 20
        const val MIN_POLL_MS = 10_000L
        const val MAX_POLL_MS = 15 * 60_000L
        private const val NOTIFICATION_ID = 0x5158

        /** The server's delay, at least [MIN_POLL_MS], doubled per poll so far, at most [MAX_POLL_MS]. */
        fun pollDelayMs(serverMs: Long, polls: Int): Long =
            (serverMs.coerceAtLeast(MIN_POLL_MS) shl polls.coerceIn(0, 7)).coerceAtMost(MAX_POLL_MS)
    }
}
