package fieldvoice.sync.upload

import fieldvoice.sync.api.ApiFailure

/** Who holds a Session's upload lease (08 §3.3, F4). Stored in `session.leaseOwner`. */
object LeaseOwners {
    /** [InServiceUploader], inside the capture service during a shift (no job quota, F4). */
    const val SERVICE = "service"

    /** [SessionSyncWorker], the WorkManager fallback after the shift or after process death. */
    const val WORKER = "worker"
}

/** What one [SessionUploader.syncOnce] achieved (08 §1.7). */
sealed interface SyncOutcome {
    /** Finalized (UPLOADED), or nothing is left to do for this Session (trashed, failed, gone). */
    data object Done : SyncOutcome

    /** Still RECORDING and every chunk so far is on the server; the next chunk or the seal kicks again. */
    data object MoreLater : SyncOutcome

    /** A transient failure. [afterMs] is the server's `Retry-After`, if it sent one. */
    data class Retry(val afterMs: Long?, val reason: String) : SyncOutcome

    /**
     * No usable upload credential (empty slot, 401 after refresh), or the Session was recorded before
     * enrolment and the phone still isn't registered. The work stays queued until sign-in.
     */
    data class WaitForSignIn(val reason: String) : SyncOutcome

    /** Permanent: the row is FAILED (or, while still RECORDING, will be at the next run after the seal). */
    data class Failed(val reason: String) : SyncOutcome

    /** The other uploader holds the lease: it does the work. */
    data object Leased : SyncOutcome
}

/** The request a failure answered (the retry table differs for a 404 only). */
enum class UploadStep { OPEN, CHUNK, EVENTS, TRAIL, DRAFT, FINALIZE }

/** What to do about one failed request (08 §3.5 retry classification). */
sealed interface RetryDecision {
    /** Back off and try again; honour [afterMs] (`Retry-After`) when set. */
    data class Retry(val afterMs: Long?) : RetryDecision

    /** 401 after the slot's refresh, or no credential: "Sign in again"; work stays queued. */
    data object SignIn : RetryDecision

    /** The server forgot the Session (404 after a successful open, e.g. a reset dev database): open it again once. */
    data object Reopen : RetryDecision

    /**
     * Permanent. [bugAlarm]: the phone and server disagree about bytes (409 digest, 413, 4xx on a request
     * the phone built): mark FAILED, never overwrite server bytes, needs support (08 §3.5).
     */
    data class Fail(val reason: String, val bugAlarm: Boolean) : RetryDecision
}

/**
 * The retry table of 08 §3.5, as data (T2.6):
 *
 * | Response | Decision |
 * |---|---|
 * | IOException, timeout, 408, 429, 5xx | Retry, honouring `Retry-After` |
 * | 401 after one refresh, empty token slot | SignIn (work stays queued) |
 * | 409 (digest mismatch, session conflict) | Fail, bug alarm: never overwrite server bytes |
 * | 409 `invalid_transition` "abandoned" | not here: the uploader keeps the Session on the phone, final, no alarm |
 * | 403 / 410 (device not owned or revoked, org revoked, session deleted) | Fail (user notice) |
 * | 413 | Fail, bug alarm (chunks are ≤ 1 MB) |
 * | 404 on chunk / events / finalize / trail | Reopen once, then Fail |
 * | other 4xx (400, 404 on open, 415, 422) | Fail, bug alarm |
 * | 2xx with an undecodable body | Retry after [BAD_RESPONSE_RETRY_MS]: the server's bytes are durable, a server fix resolves it |
 */
object RetryTable {
    /** A contract mismatch won't fix itself in seconds; it must not mark field audio FAILED either. */
    const val BAD_RESPONSE_RETRY_MS: Long = 15 * 60_000L

    fun decide(step: UploadStep, f: ApiFailure): RetryDecision = when (f) {
        is ApiFailure.Network -> RetryDecision.Retry(null)
        ApiFailure.NoCredential -> RetryDecision.SignIn
        is ApiFailure.AuthRequired -> RetryDecision.SignIn
        is ApiFailure.BadResponse -> RetryDecision.Retry(BAD_RESPONSE_RETRY_MS)
        is ApiFailure.Http -> http(step, f)
    }

    private fun http(step: UploadStep, f: ApiFailure.Http): RetryDecision {
        val code = f.problem?.code
        return when {
            f.retryable -> RetryDecision.Retry(f.retryAfterSeconds?.let { it * 1000 })
            f.status == 409 -> RetryDecision.Fail("409 ${code ?: "conflict"} on $step", bugAlarm = true)
            f.status == 403 || f.status == 410 -> RetryDecision.Fail("${f.status} ${code ?: "forbidden"} on $step", bugAlarm = false)
            f.status == 413 -> RetryDecision.Fail("413 on $step", bugAlarm = true)
            f.status == 404 && step != UploadStep.OPEN -> RetryDecision.Reopen
            else -> RetryDecision.Fail("${f.status} ${code ?: ""} on $step".trim(), bugAlarm = true)
        }
    }
}
