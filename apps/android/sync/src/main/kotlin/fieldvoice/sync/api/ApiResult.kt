package fieldvoice.sync.api

import java.io.IOException

/** Outcome of one call. Calls never throw for HTTP or network errors; they return a [ApiFailure]. */
sealed interface ApiResult<out T> {
    /** 2xx. [etag] is set when the server sent one (reports). */
    data class Ok<T>(val value: T, val status: Int, val etag: String? = null) : ApiResult<T>
}

sealed interface ApiFailure : ApiResult<Nothing>, UploadResult<Nothing>, HeadChunkResult {
    /** Worth retrying later with backoff (08 §3.5 retry table). */
    val retryable: Boolean

    /** A non-2xx answer. [problem] is null when the body wasn't problem+json. */
    data class Http(val status: Int, val problem: Problem?, val retryAfterSeconds: Long? = null) : ApiFailure {
        override val retryable: Boolean get() = status == 408 || status == 429 || status >= 500
    }

    data class Network(val cause: IOException) : ApiFailure {
        override val retryable: Boolean get() = true
    }

    /** A 2xx whose body didn't match the contract. Not retryable: the server and client disagree. */
    data class BadResponse(val status: Int, val message: String?) : ApiFailure {
        override val retryable: Boolean get() = false
    }

    /**
     * 401 after the slot's refresh and one retry (08 §3.5): the user must sign in again. Work stays queued;
     * `AuthManager.state` is already `SignInRequired`, which posts the "Sign in again" notice.
     */
    data class AuthRequired(val problem: Problem?) : ApiFailure {
        override val retryable: Boolean get() = false
    }

    /** The token slot was empty: the user must sign in again (T2.5). No request was sent. */
    data object NoCredential : ApiFailure {
        override val retryable: Boolean get() = false
    }
}

/** PUT of an immutable part (chunk, events part, trail batch) keyed by a client-chosen id. */
sealed interface UploadResult<out R> {
    /** 201: stored now. */
    data class Stored<R>(val receipt: R) : UploadResult<R>

    /** 200: the same bytes were already stored. Counts as success. */
    data class Duplicate<R>(val receipt: R) : UploadResult<R>

    /** 409: the key is already used by **different** bytes. Retrying can never succeed; this is a bug to report. */
    data class Conflict(val problem: Problem?) : UploadResult<Nothing>
}

val UploadResult<*>.isDurable: Boolean get() = this is UploadResult.Stored<*> || this is UploadResult.Duplicate<*>

sealed interface HeadChunkResult {
    /** 200. [reprDigest] is the stored `Repr-Digest` header, e.g. `sha-256=:…:`. */
    data class Present(val reprDigest: String?) : HeadChunkResult
    data object Absent : HeadChunkResult
}

/** The server's answer to `DELETE /sessions/{sid}` ([UploadClient.cancelSession]). */
sealed interface CancelOutcome {
    /** 200: deleted what it held; the Session is abandoned. */
    data object Cancelled : CancelOutcome

    /** 404: the server never saw the Session. Nothing to delete. */
    data object NotOnServer : CancelOutcome

    /** 409 ([code] `invalid_transition`): already finalized or processed; it stays on the server. */
    data class TooLate(val code: String?) : CancelOutcome
}

/** The server's answer to `POST /sessions/{sid}/discard` ([UploadClient.discardSession]). */
sealed interface DiscardOutcome {
    /** 200: the seal is recorded as discarded; anything stored for the Session is gone (repeats are 200 too). */
    data object Discarded : DiscardOutcome

    /** 404: the manifest's device isn't a live device of the caller (signed out, re-enrolled, revoked). */
    data object NotOnServer : DiscardOutcome

    /** 409 ([code] `invalid_transition`): already finalized, or urgent; it stays on the server. */
    data class TooLate(val code: String?) : DiscardOutcome
}
