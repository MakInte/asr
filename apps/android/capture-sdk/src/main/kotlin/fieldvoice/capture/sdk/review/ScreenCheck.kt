package fieldvoice.capture.sdk.review

import fieldvoice.core.model.review.SessionTranscript
import fieldvoice.core.model.review.TranscriptCheck
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.CheckState
import fieldvoice.storage.db.PhotoEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.SubmissionOutboxEntity
import fieldvoice.sync.check.SubmissionSender
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Where a transcript check is (Rscribe T7.6). */
enum class CheckPhase {
    /** The server hasn't sent its transcript yet; the phone's draft, if any, is shown marked "draft". */
    WAITING,
    /** The scouter can check it now. */
    TO_CHECK,
    /** Checked; on its way to the server. */
    SENDING,
    /** The server has the check; the report follows. */
    SENT,
    /** The server stopped waiting: the report is made from the words as heard, corrected in review. */
    EXPIRED,
    /** The server refused it for good. */
    FAILED,
    ;

    companion object {
        fun of(s: CheckState) = when (s) {
            CheckState.AWAITING -> TO_CHECK
            CheckState.PENDING, CheckState.SENDING -> SENDING
            CheckState.ACKED -> SENT
            CheckState.EXPIRED -> EXPIRED
            CheckState.FAILED -> FAILED
        }
    }
}

/** One of the Session's photos as the check shows it: kept unless the scouter removes it. */
data class CheckPhoto(val id: String, val kind: String, val takenAtUtcMs: Long, val refused: Boolean)

/**
 * The "Check transcript" screen's content. [check] is null while [phase] is WAITING; [draft] is the
 * phone's own transcript until then. [dueUtcMs]: when the server stops waiting (null for an urgent
 * report, checked after it was made: [afterReport]).
 */
data class CheckView(
    val sessionId: String,
    val phase: CheckPhase,
    val check: TranscriptCheck?,
    val draft: DraftPreview?,
    val dueUtcMs: Long?,
    val afterReport: Boolean,
    val photos: List<CheckPhoto>,
    val lastError: String?,
)

/** A check that waits for the scouter, for the queue and the home screen. */
data class CheckSummary(val sessionId: String, val dueUtcMs: Long?, val afterReport: Boolean, val lowWords: Int, val preview: String)

/**
 * The transcript check's screen data and writes (Rscribe T7.6). Like [ScreenReview] it never calls the
 * network: a submitted check goes into `submission_outbox` and [kick] starts its run.
 */
class ScreenCheck(
    private val repo: () -> SessionRepository,
    private val kick: () -> Unit,
    private val newKey: () -> String,
) {
    /** Checks that wait for the scouter, the soonest due first (after-report ones last). */
    fun open(): Flow<List<CheckSummary>> = repo().observeChecks().map { rows ->
        rows.filter { it.state == CheckState.AWAITING }
            .mapNotNull { r -> transcript(r)?.let { summary(r, it) } }
            .sortedWith(compareBy(nullsLast()) { it.dueUtcMs })
    }.distinctUntilChanged()

    fun observe(sid: String): Flow<CheckView?> {
        val r = repo()
        return combine(r.observeCheck(sid), r.observeDraft(sid), r.photos().observeForSession(sid)) { row, draft, photos ->
            val kept = photos.filter { it.layer == PhotoEntity.LAYER_PHOTO }
                .map { CheckPhoto(it.id, it.kind, it.takenAtUtcMs, it.state == PhotoEntity.STATE_REFUSED) }
            val t = row?.let { transcript(it) }
            if (row == null || t == null) {
                CheckView(sid, CheckPhase.WAITING, null, draft?.let { DraftPreview.of(it) }, null, false, kept, null)
            } else {
                CheckView(sid, CheckPhase.of(row.state), TranscriptCheck.of(t), null, row.dueUtcMs, afterReport(t), kept, row.lastError)
            }
        }.distinctUntilChanged()
    }

    /**
     * The scouter's [check] of [sid] with the photos they kept ([keep], ids of [CheckView.photos]) into
     * the outbox. False when it isn't waiting for a check any more (sent already, or expired).
     */
    suspend fun submit(sid: String, check: TranscriptCheck, keep: List<String>): Boolean {
        val r = check.request(keep.distinct())
        val added = repo().submitCheck(
            sid, r.verifiedText,
            FieldVoiceJson.encodeToString(SubmissionSender.EDITS, r.wordEdits),
            FieldVoiceJson.encodeToString(SubmissionSender.IDS, r.photoIds),
            newKey(),
        )
        if (added) kick()
        return added
    }

    /** "Yes, confirm" by voice: the words as heard and every photo not refused. */
    suspend fun confirmAsHeard(sid: String): Boolean {
        val row = repo().check(sid) ?: return false
        val t = transcript(row) ?: return false
        val photos = repo().photos().forSession(sid)
            .filter { it.layer == PhotoEntity.LAYER_PHOTO && it.state != PhotoEntity.STATE_REFUSED }
            .map { it.id }
        return submit(sid, TranscriptCheck.of(t), photos)
    }

    companion object {
        /** What a check is read out as, and the queue's preview (at most [PREVIEW_CHARS]). */
        const val PREVIEW_CHARS = 140

        fun transcript(row: SubmissionOutboxEntity): SessionTranscript? =
            runCatching { FieldVoiceJson.decodeFromString(SessionTranscript.serializer(), row.transcriptJson) }.getOrNull()

        fun afterReport(t: SessionTranscript) = t.verification.dueAt == null

        internal fun summary(row: SubmissionOutboxEntity, t: SessionTranscript): CheckSummary {
            val c = TranscriptCheck.of(t)
            val text = c.text
            val preview = if (text.length <= PREVIEW_CHARS) text else text.take(PREVIEW_CHARS - 1).trimEnd() + "…"
            return CheckSummary(row.sessionId, row.dueUtcMs, afterReport(t), c.lowCount, preview)
        }
    }
}
