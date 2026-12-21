package fieldvoice.sync.upload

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
import fieldvoice.core.model.session.SessionLifecycle
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.RetryAfter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * What [SessionSyncWorker] needs, registered once per process (`CaptureSdk.configure`, from
 * `Application.onCreate`, which runs before any worker). Workers are created by WorkManager's default
 * factory, so they look it up here.
 */
object SyncWorkers {
    class Graph(
        val uploader: SessionUploader,
        val scheduler: WorkUploadScheduler,
        /** Cancels discarded Sessions on the server ([CancelSessionWorker]). */
        val canceller: SessionCanceller? = null,
        /** Discards trashed sealed Sessions on the server ([DiscardSessionWorker]). */
        val discarder: SessionDiscarder? = null,
    )

    /** Built lazily on the worker's thread (opening the encrypted database unwraps a Keystore key). */
    @Volatile var graph: (() -> Graph)? = null
}

/**
 * The WorkManager fallback (08 §3.5): after the shift, after process death, or while no shift runs.
 * One unique work per Session, `sync-<sid>`. Normal: `APPEND_OR_REPLACE` (a kick while the worker runs
 * queues one more run after it, so chunks encoded meanwhile are not missed), `CONNECTED` (or `UNMETERED`
 * for Wi-Fi-only, never for urgent), exponential backoff from 30 s. Urgent: `REPLACE`, expedited with
 * [OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST] (an exhausted expedited quota, e.g. on Android 16
 * while our FGS runs, degrades to normal work instead of dropping it), backoff from 10 s.
 */
class WorkUploadScheduler(
    private val workManager: () -> WorkManager,
    private val repo: SessionRepository,
    private val wifiOnly: () -> Boolean = { false },
) : UploadScheduler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun kick(id: String, urgent: Boolean) = enqueue(id, urgent)

    /** Startup, connectivity, a sweep: make sure each pending Session has work, without stacking runs. */
    override fun kickAll() {
        scope.launch {
            repo.inStatus(SessionLifecycle.UPLOADABLE).forEach {
                enqueue(it.id, it.urgentHint, policy = ExistingWorkPolicy.KEEP)
            }
        }
    }

    /**
     * Sign-in: work held for a credential sits in backoff (it retried with none), and [kickAll]'s `KEEP`
     * would leave it there for minutes. Replace it so held Sessions go now; a run in flight has no
     * credential to lose.
     */
    override fun onCredentialsChanged() {
        scope.launch {
            repo.inStatus(SessionLifecycle.UPLOADABLE).forEach {
                enqueue(it.id, it.urgentHint, policy = ExistingWorkPolicy.REPLACE)
            }
        }
    }

    /** [delayMs] > 0 (a `Retry-After`) can't be expedited: expedited work never waits. */
    fun enqueue(id: String, urgent: Boolean, delayMs: Long = 0, policy: ExistingWorkPolicy? = null, throttled: Int = 0) {
        val p = policy ?: if (urgent && delayMs == 0L) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE
        workManager().enqueueUniqueWork(uniqueName(id), p, request(id, urgent, delayMs, wifiOnly(), throttled))
    }

    companion object {
        const val KEY_SID = "sid"
        const val KEY_URGENT = "urgent"
        /** Throttled answers (`Retry-After`) before this run: they count as attempts for the backoff. */
        const val KEY_THROTTLED = "throttled"
        const val TAG = "fv-sync"
        const val NORMAL_BACKOFF_S = 30L
        const val URGENT_BACKOFF_S = 10L

        fun uniqueName(id: String) = "sync-$id"

        /** The app's scheduler over the process's WorkManager (default initializer). */
        fun forContext(context: Context, repo: SessionRepository, wifiOnly: () -> Boolean = { false }) =
            WorkUploadScheduler({ WorkManager.getInstance(context.applicationContext) }, repo, wifiOnly)

        fun backoffMs(urgent: Boolean) = (if (urgent) URGENT_BACKOFF_S else NORMAL_BACKOFF_S) * 1000

        fun request(id: String, urgent: Boolean, delayMs: Long = 0, wifiOnly: Boolean = false, throttled: Int = 0): OneTimeWorkRequest {
            val network = if (wifiOnly && !urgent) NetworkType.UNMETERED else NetworkType.CONNECTED
            return OneTimeWorkRequestBuilder<SessionSyncWorker>()
                .setInputData(workDataOf(KEY_SID to id, KEY_URGENT to urgent, KEY_THROTTLED to throttled))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, if (urgent) URGENT_BACKOFF_S else NORMAL_BACKOFF_S, TimeUnit.SECONDS)
                .addTag(TAG)
                .apply {
                    if (delayMs > 0) setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    else if (urgent) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
                .build()
        }
    }
}

/**
 * Uploads one Session under the [LeaseOwners.WORKER] lease. Never starts capture (10 §0 item 2): it only
 * reads sealed or recording packages and talks to the upload-only endpoints.
 *
 * Result: success when done, still recording with nothing pending, or permanently failed (the row says
 * FAILED); retry for transient errors, a missing credential (stays queued until sign-in) or a lease the
 * in-service uploader holds. A `Retry-After` is honoured by appending a delayed run and succeeding; the
 * delay is clamped by [RetryAfter.delayMs] and the throttle counts as an attempt (carried in
 * [WorkUploadScheduler.KEY_THROTTLED]), so a server can neither make the phone hammer it nor park the
 * upload for days.
 * If the system stops the worker (constraints, Android 16 job quota) the coroutine is cancelled, the HTTP
 * call interrupted and the lease released; WorkManager reschedules it.
 */
class SessionSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(WorkUploadScheduler.KEY_SID) ?: return Result.failure()
        val urgent = inputData.getBoolean(WorkUploadScheduler.KEY_URGENT, false)
        val graph = SyncWorkers.graph?.invoke() ?: return Result.retry()
        return when (val out = graph.uploader.syncOnce(id, LeaseOwners.WORKER)) {
            SyncOutcome.Done, SyncOutcome.MoreLater, is SyncOutcome.Failed -> Result.success()
            is SyncOutcome.Retry -> {
                val after = out.afterMs
                if (after != null) {
                    val attempt = runAttemptCount + inputData.getInt(WorkUploadScheduler.KEY_THROTTLED, 0)
                    val delay = RetryAfter.delayMs(after, WorkUploadScheduler.backoffMs(urgent), attempt)
                    graph.scheduler.enqueue(id, urgent, delayMs = delay, policy = ExistingWorkPolicy.APPEND_OR_REPLACE, throttled = attempt + 1)
                    Result.success()
                } else {
                    Result.retry()
                }
            }
            SyncOutcome.Leased, is SyncOutcome.WaitForSignIn -> Result.retry()
        }
    }

    /** Expedited work runs as a foreground service before Android 12: see [QuietForeground]. */
    override suspend fun getForegroundInfo(): ForegroundInfo =
        QuietForeground.info(applicationContext, NOTIFICATION_ID, "Uploading field reports")

    private companion object {
        const val NOTIFICATION_ID = 0x5157
    }
}
