package fieldvoice.sync.check

import fieldvoice.core.model.review.SubmitRequest
import fieldvoice.core.model.review.WordEdit
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.CheckState
import fieldvoice.storage.db.PhotoEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.SubmissionOutboxEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.review.OutboxRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** What one [SubmissionSender.sendAll] did. */
data class CheckRun(val outcome: OutboxRun.Outcome, val acked: Int = 0, val expired: Int = 0, val failed: Int = 0)

/**
 * Sends the scouter's transcript checks (`POST /sessions/{sid}/submit`, Rscribe T7.6) with the same
 * rules as the revision outbox ([fieldvoice.sync.review.RevisionSender]):
 *
 * - each check carries its own Idempotency-Key, fixed when the scouter submitted, so a resend after a
 *   crash or a lost answer is a replay (202 `Idempotent-Replayed`), never a second check;
 * - network, 5xx and 429 stop the run and retry it; 401 or no credential waits for sign-in;
 * - 409 (`already_verified`, `verify_timed_out`, `not_awaiting_verify`): the server moved on without
 *   it. EXPIRED, not failed: the report arrives through the result fetch, made from the words as heard,
 *   and the scouter corrects it there;
 * - 422 `unknown_photo`: the words matter more than the photos, so the check goes again without them;
 * - any other refusal fails the check for good (a bug: the phone computes the text as the server does);
 * - a 2xx it can't read: the server took it; ACKED.
 *
 * **Photos.** A kept photo still waiting to upload holds its check back (the server would refuse an id
 * it hasn't stored); a photo the server refused is left out.
 */
class SubmissionSender(
    private val repo: SessionRepository,
    private val client: () -> ReadClient?,
    private val log: (String) -> Unit = {},
) {
    private class Stop(val outcome: OutboxRun.Outcome) : Exception(null, null, false, false)

    private var acked = 0
    private var expired = 0
    private var failed = 0

    suspend fun sendAll(): CheckRun {
        acked = 0; expired = 0; failed = 0
        val rows = repo.pendingChecks()
        if (rows.isEmpty()) return run(OutboxRun.Outcome.Drained)
        val api = client() ?: return run(OutboxRun.Outcome.WaitForSignIn)
        var waitingForPhotos = false
        return try {
            for (row in rows) {
                val photos = photos(row)
                if (photos == null) {
                    waitingForPhotos = true
                    continue
                }
                send(api, row, photos)
            }
            run(if (waitingForPhotos) OutboxRun.Outcome.Retry(PHOTO_WAIT_MS, "photos still uploading") else OutboxRun.Outcome.Drained)
        } catch (s: Stop) {
            run(s.outcome)
        }
    }

    private fun run(o: OutboxRun.Outcome) = CheckRun(o, acked, expired, failed)

    /** The kept photos to name, or null while one of them still waits to upload. */
    private suspend fun photos(row: SubmissionOutboxEntity): List<String>? {
        val ids = row.photoIdsJson?.let { runCatching { FieldVoiceJson.decodeFromString(IDS, it) }.getOrNull() }.orEmpty()
        if (ids.isEmpty()) return ids
        val local = repo.photos().byIds(ids).associateBy { it.id }
        if (ids.any { local[it]?.state == PhotoEntity.STATE_PENDING }) return null
        return ids.filter { local[it]?.state != PhotoEntity.STATE_REFUSED }
    }

    private suspend fun send(api: ReadClient, row: SubmissionOutboxEntity, photos: List<String>) {
        val sid = row.sessionId
        val key = row.idempotencyKey
        val text = row.verifiedText
        val edits = row.editsJson?.let { runCatching { FieldVoiceJson.decodeFromString(EDITS, it) }.getOrNull() }
        if (key == null || text == null || edits == null) return fail(row, "unreadable check")
        repo.checkSending(sid)
        var request = SubmitRequest(text, edits, photos)
        while (true) {
            when (val r = runInterruptible(Dispatchers.IO) { api.submitSession(sid, request, key) }) {
                is ApiResult.Ok -> return ack(sid, if (request.photoIds.size < photos.size) "photos left out: unknown_photo" else null)
                is ApiFailure -> when {
                    r is ApiFailure.Http && r.status == 422 && r.problem?.code == "unknown_photo" && request.photoIds.isNotEmpty() -> {
                        log("check $sid: the server doesn't know its photos; sending the words alone")
                        request = request.copy(photoIds = emptyList())
                    }
                    else -> return failed(row, r)
                }
            }
        }
    }

    private suspend fun ack(sid: String, note: String?) {
        repo.checkSettled(sid, CheckState.ACKED, note)
        acked++
    }

    private suspend fun failed(row: SubmissionOutboxEntity, f: ApiFailure) {
        when (f) {
            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> {
                repo.checkRetryLater(row.sessionId, "sign-in required")
                throw Stop(OutboxRun.Outcome.WaitForSignIn)
            }
            is ApiFailure.Network -> retryLater(row, null, "network: ${f.cause.javaClass.simpleName}")
            is ApiFailure.BadResponse -> {
                log("check ${row.sessionId}: bug: unreadable ${f.status}: ${f.message}")
                ack(row.sessionId, "unreadable answer ${f.status}")
            }
            is ApiFailure.Http -> when {
                f.retryable -> retryLater(row, f.retryAfterSeconds?.let { it * 1000 }, "http ${f.status}")
                f.status == 409 -> {
                    log("check ${row.sessionId}: the server no longer waits (${f.problem?.code})")
                    repo.checkSettled(row.sessionId, CheckState.EXPIRED, "http 409 ${f.problem?.code.orEmpty()}".trim())
                    expired++
                }
                else -> fail(row, "http ${f.status} ${f.problem?.code.orEmpty()}".trim())
            }
        }
    }

    private suspend fun retryLater(row: SubmissionOutboxEntity, afterMs: Long?, reason: String): Nothing {
        repo.checkRetryLater(row.sessionId, reason)
        throw Stop(OutboxRun.Outcome.Retry(afterMs, reason))
    }

    private suspend fun fail(row: SubmissionOutboxEntity, reason: String) {
        log("check ${row.sessionId} failed: $reason")
        repo.checkSettled(row.sessionId, CheckState.FAILED, reason)
        failed++
    }

    companion object {
        /** A kept photo still uploading: look again after this long. */
        const val PHOTO_WAIT_MS = 30_000L
        val IDS = ListSerializer(String.serializer())
        val EDITS = ListSerializer(WordEdit.serializer())
    }
}
