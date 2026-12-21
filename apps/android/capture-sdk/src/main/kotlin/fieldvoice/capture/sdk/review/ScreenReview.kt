package fieldvoice.capture.sdk.review

import fieldvoice.capture.sdk.stt.DraftStt
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.ReviewPolicy
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.DraftTranscriptEntity
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.review.LocalEdits
import fieldvoice.sync.review.OutboxKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** A report's outcome on the phone (the Room status, for the UI). */
enum class ReportPhase { DRAFT, NEEDS_REVIEW, AUTO_PENDING, CONFIRMED, DISCARDED, ACKNOWLEDGED, DISPATCHED, RESOLVED }

/**
 * Where a Session is on its way (04 §2.4): Recorded → Uploading → Processing → Needs review → Sending →
 * Sent → Acknowledged, or Failed, Discarded, Answered (a question; the answer is read, never confirmed), or no
 * report (a command, nothing said).
 */
enum class QueueStage(val dots: Int) {
    RECORDED(1), UPLOADING(1), PROCESSING(2), NEEDS_REVIEW(3), SENDING(3), SENT(4), ACKNOWLEDGED(5),
    FAILED(0), DISCARDED(0), NO_REPORT(3), ANSWERED(0);

    companion object { const val DOTS = 5 }
}

data class QueueReport(
    val reportId: String,
    /** The stored version: what a confirm from the queue (batch review) is made against. */
    val version: Int,
    val title: String?,
    val type: String,
    val severity: Severity,
    val phase: ReportPhase,
    /** One of its revisions waits for the worker after the server changed the report (T4.5). */
    val conflict: Boolean,
    /** A Q&A answer: never confirmed, so never in review or a batch confirm. */
    val answer: Boolean = false,
)

data class QueueItem(
    val sessionId: String,
    val createdUtcMs: Long,
    val durationMs: Long?,
    val urgent: Boolean,
    val stage: QueueStage,
    val report: QueueReport?,
    val lastError: String?,
    /** The on-device draft's text (T5.17), only until the server's result is on the phone. */
    val draft: String? = null,
)

/**
 * The phone's draft transcript as the review screen previews it (T5.16, T5.17): shown, marked as a
 * draft, while the report has no transcript from the server; the server's replaces it.
 */
data class DraftPreview(val text: String, val words: List<Word>, val modelId: String) {
    /** [startMs] from the first sample of the Session's audio, like the server's word times. */
    data class Word(val w: String, val startMs: Long, val conf: Float?)

    companion object {
        fun of(d: DraftTranscriptEntity): DraftPreview {
            val words = runCatching { DraftStt.words(d.wordsJson) }.getOrDefault(emptyList())
            return DraftPreview(d.text, words.map { Word(it.w, it.startMs, it.conf) }, d.modelId)
        }
    }
}

/** The queue screen's content; [lastSyncedUtcMs]: the last upload accepted or result fetched. */
data class QueueSnapshot(val items: List<QueueItem>, val lastSyncedUtcMs: Long?) {
    val needsReview: List<QueueItem> get() = items.filter { it.stage == QueueStage.NEEDS_REVIEW }
}

/**
 * One report as the review screen shows it: the stored copy with the worker's unsent edits on it
 * ([edited] names them), [version] the stored one (what a new revision is made against).
 */
data class ReviewView(
    val reportId: String,
    val sessionId: String,
    val version: Int,
    val phase: ReportPhase,
    val item: ReviewItem,
    val edited: Set<String>,
    /** Revisions not yet settled with the server. */
    val unsent: Int,
    val conflict: Boolean,
    /** When the Session was recorded (wall clock), if the phone still has it. */
    val recordedUtcMs: Long? = null,
    /** The on-device draft while [item] has no transcript from the server yet (T5.17). */
    val draft: DraftPreview? = null,
)

/**
 * The review screen's and queue screen's data (T4.6, 04 §2.3–2.4). It never calls the network: a
 * revision goes into the outbox (08 §6.4) and [kick] starts its run (true: expedited).
 */
class ScreenReview(
    private val repo: () -> SessionRepository,
    private val store: () -> SessionFileStore,
    private val kick: (Boolean) -> Unit,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    fun queue(): Flow<QueueSnapshot> = repo().observeQueueWithReports().map { q ->
        val reports = q.reports.associateBy { it.sessionId }
        val rows = q.revisions.groupBy { it.reportId }
        val drafts = q.drafts.associate { it.sessionId to it.text }
        val items = q.sessions.filter { it.purpose != SessionPurpose.SLOT_ANSWER }.map { s ->
            val r = reports[s.id]
            item(s, r, r?.let { rows[it.reportId] }.orEmpty(), drafts[s.id])
        }
        val synced = (q.sessions.mapNotNull { it.committedUtcMs } + q.reports.map { it.fetchedUtcMs }).maxOrNull()
        QueueSnapshot(items, synced)
    }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(reportId: String): Flow<ReviewView?> = repo().observeReportWithRevisions(reportId).flatMapLatest { (r, rows) ->
        if (r == null) return@flatMapLatest flowOf(null)
        val recorded = repo().get(r.sessionId)?.createdUtcMs
        repo().observeDraft(r.sessionId).map { d ->
            view(r, rows)?.let { v -> v.copy(recordedUtcMs = recorded, draft = preview(v, d)) }
        }
    }.distinctUntilChanged()

    /**
     * [r] into the outbox: a confirm or discard decides the report (as the voice review does); an edit
     * only queues. False when the revision can't be sent (a slot answer, a bad severity) or is already queued.
     */
    suspend fun submit(r: Revision): Boolean {
        val row = OutboxRows.of(r, nowUtcMs()) ?: return false
        val repo = repo()
        val added = when (r) {
            is Revision.Confirm -> repo.submitRevision(row, ReportStatus.CONFIRMED)
            is Revision.Discard -> repo.submitRevision(row, ReportStatus.DISCARDED)
            else -> repo.submitEdit(row)
        }
        if (added) kick(OutboxKind.expedited(row.kind, repo.reportUrgent(row.reportId) == true))
        return added
    }

    /**
     * The worker's track around the recording, for the map (04 §2.3 item 3): the Session's trail slice
     * from [TRACK_BEFORE_MS] before its start to its end. Empty when the package or its trail is gone.
     */
    fun trail(session: SessionId): List<TrailPoint> = runCatching {
        val s = store()
        val m = s.readManifest(session) ?: return emptyList()
        val text = s.readPackageFile(session, "trail.jsonl").decodeToString()
        val from = m.start.monoNs - TRACK_BEFORE_MS * 1_000_000
        text.lineSequence().filter { it.isNotBlank() }
            .map { FieldVoiceJson.decodeFromString(TrailPoint.serializer(), it) }
            .filter { it.boot == m.boot && it.tMonoNs in from..m.end.monoNs }
            .toList()
    }.getOrDefault(emptyList())

    companion object {
        const val TRACK_BEFORE_MS = 10 * 60_000L

        private val UNSETTLED = setOf(OutboxStatus.PENDING, OutboxStatus.SENDING, OutboxStatus.CONFLICT)

        fun phase(s: ReportStatus) = ReportPhase.valueOf(s.name)

        /**
         * The Session statuses before the server's result is on the phone: the queue shows the draft then
         * (FAILED too: it is what the worker said). From RESULT_READY on, the server's words replace it.
         */
        val DRAFT_SHOWN = setOf(
            SessionStatus.CLOSING, SessionStatus.SEALED, SessionStatus.UPLOADING, SessionStatus.UPLOADED, SessionStatus.FAILED,
        )

        /** The draft for [v] while its report has no server transcript (an urgent placeholder, T3.6); else null. */
        fun preview(v: ReviewView, d: DraftTranscriptEntity?): DraftPreview? =
            if (d != null && v.item.transcript?.segments.isNullOrEmpty()) DraftPreview.of(d) else null

        internal fun item(s: SessionEntity, r: ReportEntity?, rows: List<RevisionOutboxEntity>, draft: String? = null): QueueItem {
            val unsent = rows.count { it.status in UNSETTLED }
            val stored = r?.let { runCatching { FieldVoiceJson.decodeFromString(ReviewItem.serializer(), it.payloadJson).report }.getOrNull() }
            val answer = stored?.reviewPolicy is ReviewPolicy.AnswerPolicy
            val stage = when (s.status) {
                SessionStatus.RECORDING, SessionStatus.CLOSING, SessionStatus.SEALED -> QueueStage.RECORDED
                SessionStatus.UPLOADING -> QueueStage.UPLOADING
                SessionStatus.UPLOADED -> QueueStage.PROCESSING
                SessionStatus.FAILED -> QueueStage.FAILED
                SessionStatus.TRASHED, SessionStatus.PURGED -> QueueStage.DISCARDED
                SessionStatus.RESULT_READY, SessionStatus.REVIEWING, SessionStatus.DONE -> when (r?.status) {
                    null -> if (s.status == SessionStatus.DONE) QueueStage.NO_REPORT else QueueStage.PROCESSING
                    ReportStatus.DISCARDED -> QueueStage.DISCARDED
                    ReportStatus.NEEDS_REVIEW, ReportStatus.DRAFT -> if (answer) QueueStage.ANSWERED else QueueStage.NEEDS_REVIEW
                    ReportStatus.ACKNOWLEDGED, ReportStatus.DISPATCHED, ReportStatus.RESOLVED -> QueueStage.ACKNOWLEDGED
                    ReportStatus.CONFIRMED, ReportStatus.AUTO_PENDING -> if (unsent > 0) QueueStage.SENDING else QueueStage.SENT
                }
            }
            val report = r?.let {
                QueueReport(it.reportId, it.version, stored?.title, it.reportType, it.severity, phase(it.status), rows.any { row -> row.status == OutboxStatus.CONFLICT }, answer)
            }
            return QueueItem(
                s.id, s.createdUtcMs, s.durationMs, s.urgentHint || s.urgentServer, stage, report, s.lastError,
                draft = draft?.takeIf { it.isNotBlank() && s.status in DRAFT_SHOWN },
            )
        }

        internal fun view(r: ReportEntity, rows: List<RevisionOutboxEntity>): ReviewView? {
            val stored = runCatching { FieldVoiceJson.decodeFromString(ReviewItem.serializer(), r.payloadJson) }.getOrNull() ?: return null
            val e = LocalEdits.apply(stored, LocalEdits.pending(rows, r.version))
            return ReviewView(
                r.reportId, r.sessionId, r.version, phase(r.status), e.item, e.edited,
                unsent = rows.count { it.status in UNSETTLED }, conflict = rows.any { it.status == OutboxStatus.CONFLICT },
            )
        }
    }
}
