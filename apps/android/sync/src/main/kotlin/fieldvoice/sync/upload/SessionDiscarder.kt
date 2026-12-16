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
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.DiscardOutcome
import fieldvoice.sync.api.DiscardRequest
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.trust.UploadTrust
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.TimeUnit

/**
 * Tells the server a **sealed** Session was trashed (red team, round-2 contract §3): `POST
 * /sessions/{sid}/discard` with the manifest and the JWS made at the seal, kept by [SessionTrash] outside
 * the package ([SessionFileStore.pendingDiscard]) so the discard still goes after the 24 h purge. The server
 * records the seal seq as discarded (not missing) and cancels whatever of the Session it holds.
 *
 * 200, 404 and 409 settle it (the body is then deleted); a network or server error, or an upload run still
 * holding the Session, is retried with backoff; no credential waits for sign-in. A 422 for the signature
 * made at the seal (the device key changed since) is signed again with the current key once; any other
 * refusal is final, like [SessionCanceller]'s.
 */
class SessionDiscarder(
    private val repo: SessionRepository,
    private val store: SessionFileStore,
    private val api: () -> UploadClient?,
    private val trust: () -> UploadTrust?,
    private val log: (String) -> Unit = {},
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun discardOnce(id: String): CancelRun {
        val sid = SessionId(id)
        val pending = store.pendingDiscard(sid) ?: return CancelRun.Done("nothing to discard")
        val row = repo.get(id)
        if (row != null) {
            // Restored before it was withdrawn (no marker): it uploads again, so nothing is owed.
            if (row.status != SessionStatus.TRASHED && row.status != SessionStatus.PURGED && store.withdrawn(sid) == null) {
                store.clearPendingDiscard(sid)
                return CancelRun.Done("restored (${row.status})")
            }
            val until = row.leaseUntilUtcMs
            if (row.leaseOwner != null && until != null && until >= nowUtcMs()) return CancelRun.Retry("upload run ${row.leaseOwner} still holds it")
        }
        val client = api() ?: return CancelRun.WaitForSignIn("upload client not configured")
        return send(id, sid, client, pending, resign = pending.manifestJws == null)
    }

    private suspend fun send(id: String, sid: SessionId, client: UploadClient, pending: SessionFileStore.PendingDiscard, resign: Boolean): CancelRun {
        val jws = if (!resign) pending.manifestJws!! else {
            val signed = try {
                trust()?.signManifest(pending.manifest)
            } catch (e: RuntimeException) {
                return CancelRun.Retry("signing the manifest: ${e.message}")
            } ?: return CancelRun.WaitForSignIn("no device key yet to sign the discard")
            store.savePendingDiscard(sid, pending.copy(manifestJws = signed))
            signed
        }
        val r = runInterruptible { client.discardSession(id, DiscardRequest(pending.manifest, jws)) }
        return when (r) {
            is ApiResult.Ok -> {
                store.clearPendingDiscard(sid)
                when (val o = r.value) {
                    DiscardOutcome.Discarded -> CancelRun.Done("discarded").also { log("$id: discarded on the server") }
                    DiscardOutcome.NotOnServer -> CancelRun.Done("not on the server")
                    is DiscardOutcome.TooLate -> {
                        val why = "discard refused: already processed on the server (${o.code ?: "409"})"
                        log("$id: $why")
                        repo.recordAttempt(id, why)
                        CancelRun.Done("too late")
                    }
                }
            }
            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> CancelRun.WaitForSignIn((r as ApiFailure).toString())
            is ApiFailure -> when {
                r.retryable -> CancelRun.Retry(r.toString())
                !resign && r is ApiFailure.Http && r.status == 422 && r.problem?.code == SIGNATURE_INVALID -> {
                    log("$id: the JWS made at the seal was refused; signing the discard again")
                    send(id, sid, client, pending, resign = true)
                }
                else -> {
                    log("$id: discard refused for good: $r")
                    store.clearPendingDiscard(sid)
                    CancelRun.Done("refused: $r")
                }
            }
        }
    }

    private companion object {
        const val SIGNATURE_INVALID = "manifest_signature_invalid"
    }
}

/**
 * One unique work per trashed sealed Session, `discard-<sid>`: `CONNECTED`, exponential backoff from 30 s,
 * `KEEP`. Enqueuing it also cancels the Session's pending upload work, so nothing more of it is sent.
 */
class DiscardScheduler(private val workManager: () -> WorkManager) {
    fun enqueue(id: String) {
        val wm = workManager()
        wm.cancelUniqueWork(WorkUploadScheduler.uniqueName(id))
        wm.enqueueUniqueWork(uniqueName(id), ExistingWorkPolicy.KEEP, request(id))
    }

    companion object {
        const val KEY_SID = "sid"
        const val TAG = "fv-discard"
        const val BACKOFF_S = 30L

        fun uniqueName(id: String) = "discard-$id"

        fun forContext(context: Context) = DiscardScheduler { WorkManager.getInstance(context.applicationContext) }

        fun request(id: String): OneTimeWorkRequest = OneTimeWorkRequestBuilder<DiscardSessionWorker>()
            .setInputData(workDataOf(KEY_SID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
    }
}

/** Runs [SessionDiscarder.discardOnce]; never starts capture, never reads audio. */
class DiscardSessionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(DiscardScheduler.KEY_SID) ?: return Result.failure()
        val discarder = SyncWorkers.graph?.invoke()?.discarder ?: return Result.retry()
        return when (discarder.discardOnce(id)) {
            is CancelRun.Done -> Result.success()
            is CancelRun.Retry, is CancelRun.WaitForSignIn -> Result.retry()
        }
    }
}
