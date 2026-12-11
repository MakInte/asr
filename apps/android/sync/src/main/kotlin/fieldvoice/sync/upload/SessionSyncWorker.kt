package fieldvoice.sync.upload

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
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
    class Graph(val uploader: SessionUploader, val scheduler: WorkUploadScheduler)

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

    /** [delayMs] > 0 (a `Retry-After`) can't be expedited: expedited work never waits. */
    fun enqueue(id: String, urgent: Boolean, delayMs: Long = 0, policy: ExistingWorkPolicy? = null) {
        val p = policy ?: if (urgent && delayMs == 0L) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE
        workManager().enqueueUniqueWork(uniqueName(id), p, request(id, urgent, delayMs, wifiOnly()))
    }

    companion object {
        const val KEY_SID = "sid"
        const val KEY_URGENT = "urgent"
        const val TAG = "fv-sync"
        const val NORMAL_BACKOFF_S = 30L
        const val URGENT_BACKOFF_S = 10L

        fun uniqueName(id: String) = "sync-$id"

        /** The app's scheduler over the process's WorkManager (default initializer). */
        fun forContext(context: Context, repo: SessionRepository, wifiOnly: () -> Boolean = { false }) =
            WorkUploadScheduler({ WorkManager.getInstance(context.applicationContext) }, repo, wifiOnly)

        fun request(id: String, urgent: Boolean, delayMs: Long = 0, wifiOnly: Boolean = false): OneTimeWorkRequest {
            val network = if (wifiOnly && !urgent) NetworkType.UNMETERED else NetworkType.CONNECTED
            return OneTimeWorkRequestBuilder<SessionSyncWorker>()
                .setInputData(workDataOf(KEY_SID to id, KEY_URGENT to urgent))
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
 * in-service uploader holds. A `Retry-After` is honoured by appending a delayed run and succeeding.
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
                if (after != null && after > 0) {
                    graph.scheduler.enqueue(id, urgent, delayMs = after, policy = ExistingWorkPolicy.APPEND_OR_REPLACE)
                    Result.success()
                } else {
                    Result.retry()
                }
            }
            SyncOutcome.Leased, is SyncOutcome.WaitForSignIn -> Result.retry()
        }
    }

    /**
     * Expedited work runs as a foreground service before Android 12 (08 §3.5 notes): a quiet notification,
     * no service type, and we never call setForeground() ourselves. On 31+ it is an expedited job.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Uploads", NotificationManager.IMPORTANCE_MIN))
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Uploading field reports")
            .setOngoing(true)
            .setSilent(true)
            // Lock screen (10 §2.6, SEC-13, T2.10): private, with a generic public version.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(applicationContext, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle(PUBLIC_TITLE)
                    .setSilent(true)
                    .build(),
            )
            .build()
        return ForegroundInfo(NOTIFICATION_ID, n)
    }

    private companion object {
        const val CHANNEL = "uploads"
        const val PUBLIC_TITLE = "FieldVoice"
        const val NOTIFICATION_ID = 0x5157
    }
}
