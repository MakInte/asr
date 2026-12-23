package fieldvoice.sync.check

import fieldvoice.core.model.review.SessionTranscript
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** What one [CheckFetcher.fetch] did. */
enum class CheckFetch {
    /** A transcript now waits for the scouter's check, for the first time: tell them. */
    NEW,
    /** A fresher copy of one already waiting. */
    REFRESHED,
    /** The server no longer waits (checked elsewhere, timed out, or checks are off). */
    CLOSED,
    /** Speech recognition hasn't run yet, or the fetch failed: the result poll asks again. */
    NOT_YET,
}

/**
 * Fetches the machine transcript that waits for the scouter's check (`GET /sessions/{sid}/transcript`,
 * Rscribe T7.6) into Room's `submission_outbox`. The result fetch calls it when a Session is at stage
 * `verify`, and for an urgent report (checked after it was made). Holds the read client, like the fetch.
 */
class CheckFetcher(
    private val repo: SessionRepository,
    private val client: () -> ReadClient?,
    private val log: (String) -> Unit = {},
) {
    suspend fun fetch(sid: String): CheckFetch {
        val api = client() ?: return CheckFetch.NOT_YET
        return when (val r = runInterruptible(Dispatchers.IO) { api.getSessionTranscript(sid) }) {
            is ApiResult.Ok -> stored(sid, r.value)
            is ApiFailure -> {
                if (!(r is ApiFailure.Http && r.problem?.code == "not_transcribed")) log("$sid: transcript fetch failed: $r")
                CheckFetch.NOT_YET
            }
        }
    }

    private suspend fun stored(sid: String, t: SessionTranscript): CheckFetch {
        if (t.sessionId != sid) return CheckFetch.NOT_YET.also { log("$sid: bug: transcript of ${t.sessionId}") }
        val status = t.verification.status
        if (!status.open) {
            repo.checkExpired(sid, "server: ${status.name.lowercase()}")
            return CheckFetch.CLOSED
        }
        val json = FieldVoiceJson.encodeToString(SessionTranscript.serializer(), t)
        return if (repo.storeCheck(sid, json, dueUtcMs(t.verification.dueAt))) CheckFetch.NEW else CheckFetch.REFRESHED
    }

    companion object {
        /** The server's `due_at` (RFC 3339 with an offset) as epoch ms; null when absent or unreadable. */
        fun dueUtcMs(dueAt: String?): Long? = dueAt?.let {
            try {
                OffsetDateTime.parse(it).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }
}
