package fieldvoice.sync.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.CancelOutcome
import fieldvoice.sync.api.UploadClient
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.TimeUnit

/** How one cancel attempt ended. */
sealed interface CancelRun {
    /** Settled: cancelled, never on the server, too late (logged), restored from the trash, or refused for good. */
    data class Done(val detail: String) : CancelRun

    /** Try again with backoff: a network or server error, or an upload run still holds the Session. */
    data class Retry(val reason: String) : CancelRun

    /** No upload credential now; the work stays queued. */
    data class WaitForSignIn(val reason: String) : CancelRun
}

/**
 * Tells the server a discarded Session is cancelled (red team): "cancel recording" or Trash marked the
 * Session TRASHED on the phone only, while its opening, chunks or events may already have gone up. Sends
 * `DELETE /sessions/{sid}` with the upload-only client, once no upload run holds the Session (an upload
 * in flight stops at its next request: it sees TRASHED), and not for a Session restored from the trash.
 */
class SessionCanceller(
    private val repo: SessionRepository,
    private val api: () -> UploadClient?,
    private val log: (String) -> Unit = {},
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    /** The package is marked withdrawn (`SessionFileStore.withdrawn`): restored on the phone only, still cancelled. */
    private val withdrawn: (String) -> Boolean = { false },
) {
    suspend fun cancelOnce(id: String): CancelRun {
        val row = repo.get(id)
        // Purged after its 24 h in the trash: the cancel is still owed.
        if (row != null) {
            val restored = row.status != SessionStatus.TRASHED && row.status != SessionStatus.PURGED
            if (restored && !withdrawn(id)) return CancelRun.Done("restored (${row.status})")
            val until = row.leaseUntilUtcMs
            if (row.leaseOwner != null && until != null && until >= nowUtcMs()) return CancelRun.Retry("upload run ${row.leaseOwner} still holds it")
        }
        val client = api() ?: return CancelRun.WaitForSignIn("upload client not configured")
        return when (val r = runInterruptible { client.cancelSession(id) }) {
            is ApiResult.Ok -> when (val o = r.value) {
                CancelOutcome.Cancelled -> CancelRun.Done("cancelled").also { log("$id: cancelled on the server") }
                CancelOutcome.NotOnServer -> CancelRun.Done("not on the server")
                is CancelOutcome.TooLate -> {
                    // Already finalized there: it will be processed. Kept on the row so the worker can be told.
                    val why = "cancel refused: already processed on the server (${o.code ?: "409"})"
                    log("$id: $why")
                    repo.recordAttempt(id, why)
                    CancelRun.Done("too late")
                }
            }
            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> CancelRun.WaitForSignIn((r as ApiFailure).toString())
            is ApiFailure -> if (r.retryable) CancelRun.Retry(r.toString()) else {
                log("$id: cancel refused for good: $r")
                CancelRun.Done("refused: $r")
            }
        }
    }
}

/**
 * One unique work per discarded Session, `cancel-<sid>`: `CONNECTED`, exponential backoff from 30 s,
 * `KEEP` (a second trash of the same Session adds nothing). Enqueuing it also cancels the Session's
 * pending upload work, so nothing more of it is sent.
 */
class CancelScheduler(private val workManager: () -> WorkManager) {
    fun enqueue(id: String) {
        val wm = workManager()
        wm.cancelUniqueWork(WorkUploadScheduler.uniqueName(id))
        wm.enqueueUniqueWork(uniqueName(id), ExistingWorkPolicy.KEEP, request(id))
    }

    companion object {
        const val KEY_SID = "sid"
        const val TAG = "fv-cancel"
        const val BACKOFF_S = 30L

        fun uniqueName(id: String) = "cancel-$id"

        fun forContext(context: Context) = CancelScheduler { WorkManager.getInstance(context.applicationContext) }

        fun request(id: String): OneTimeWorkRequest = OneTimeWorkRequestBuilder<CancelSessionWorker>()
            .setInputData(workDataOf(KEY_SID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
    }
}

/** Runs [SessionCanceller.cancelOnce]; never starts capture, never reads content. */
class CancelSessionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(CancelScheduler.KEY_SID) ?: return Result.failure()
        val canceller = SyncWorkers.graph?.invoke()?.canceller ?: return Result.retry()
        return when (canceller.cancelOnce(id)) {
            is CancelRun.Done -> Result.success()
            is CancelRun.Retry, is CancelRun.WaitForSignIn -> Result.retry()
        }
    }
}
