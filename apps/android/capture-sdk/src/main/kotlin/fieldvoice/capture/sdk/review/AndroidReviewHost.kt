package fieldvoice.capture.sdk.review

import fieldvoice.core.telemetry.Telemetry
import fieldvoice.capture.sdk.feedback.AndroidFeedback
import fieldvoice.capture.sdk.runtime.CaptureController
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.ReviewSubject
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ConfirmationAction
import fieldvoice.sync.api.ConfirmationChannel
import fieldvoice.sync.api.ConfirmationRequest
import fieldvoice.sync.result.ReviewNotifier
import fieldvoice.sync.review.OutboxKind
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/**
 * The service side of [ReviewCoordinator] (T4.4): lines go to [AndroidFeedback]'s TTS, whose callbacks
 * come back to the capture thread through [post]; outcomes and queue states go to Room on [io] (the
 * capture thread never waits on the database).
 *
 * Echo cancelling ([echoCanceler]) is on while any read-back line is queued or playing and off once the
 * last one ends or is cut; whether the device has it is logged once per shift (`review_aec`), since
 * without it a command said over the read-back is often missed (evals/android-replay: tts_* cases).
 *
 * Called on the capture thread, except [lineListener]'s callbacks (feedback or TTS thread).
 */
internal class AndroidReviewHost(
    private val feedback: AndroidFeedback,
    private val repo: () -> SessionRepository,
    private val io: ExecutorService,
    private val notifier: ReviewNotifier,
    private val post: ((CaptureController) -> Unit) -> Unit,
    private val echoCanceler: (Boolean) -> Boolean,
    private val shiftLog: (EventBody) -> Unit,
    private val telemetryOut: Telemetry,
    /** Starts the outbox run (T4.5); true to expedite it. Called on [io] after the row is written. */
    private val sendRevisions: (Boolean) -> Unit = {},
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) : ReviewHost {
    /** Lines handed to the TTS and not yet ended (capture thread). */
    private val lines = HashSet<Long>()
    private var aecReported = false

    override fun speak(u: Utterance) {
        if (lines.isEmpty()) {
            val on = echoCanceler(true)
            if (!aecReported) {
                aecReported = true
                telemetryOut.event("review_aec", mapOf("available" to on))
            }
        }
        lines += u.id
        feedback.speakLine(u.id, u.text, lineListener(u.id))
    }

    override fun stopSpeech() {
        feedback.stopLines()
        lines.clear()
        echoCanceler(false)
    }

    override fun earcon(kind: EarconKind) = feedback.cue(Effect.Earcon(kind))

    override fun submit(revision: Revision) {
        val row = outboxRow(revision, nowUtcMs()) ?: return telemetry("review_revision_unsent", mapOf("kind" to revision.javaClass.simpleName))
        val status = if (revision is Revision.Discard) ReportStatus.DISCARDED else ReportStatus.CONFIRMED
        write("submit") { repo ->
            repo.submitRevision(row, status).also { added ->
                if (added) sendRevisions(OutboxKind.expedited(row.kind, repo.report(row.reportId)?.urgent == true))
            }
        }
    }

    override fun announced(report: ReportId) = write("announced") { it.voiceAnnounced(report.value) }

    override fun deferred(report: ReportId, voiceAgain: Boolean) = write("deferred") { it.voiceDeferred(report.value, voiceAgain) }

    override fun notifyReview(report: ReportId) = notifier.reportsReady(1)

    override fun answered(report: ReportId) = write("answered") { it.voiceDone(report.value) }

    override fun log(body: EventBody) = shiftLog(body)

    override fun telemetry(name: String, fields: Map<String, Any?>) = telemetryOut.event(name, fields)

    /** TTS callbacks, posted to the capture thread with the line's bookkeeping. */
    private fun lineListener(id: Long) = object : AndroidFeedback.LineListener {
        override fun progress(charOffset: Int) = post { it.reviewTtsProgress(id, charOffset) }
        override fun done() = post { ended(id); it.reviewTtsDone(id) }
        override fun failed(reason: String) = post { ended(id); it.reviewTtsFailed(id, reason) }
    }

    private fun ended(id: Long) {
        if (lines.remove(id) && lines.isEmpty()) echoCanceler(false)
    }

    private fun write(what: String, block: suspend (SessionRepository) -> Boolean) {
        try {
            io.execute {
                try {
                    if (!runBlocking { block(repo()) }) telemetryOut.event("review_write_missed", mapOf("what" to what))
                } catch (t: Exception) {
                    telemetryOut.error("review_write_failed", t, mapOf("what" to what))
                }
            }
        } catch (_: RejectedExecutionException) {
            // the service is stopping; the report stays in the voice queue
        }
    }

    companion object {
        /**
         * The outbox row for [r] (`RevisionSender` sends it): a 08 §6.5 confirmation. "Confirm and alert
         * dispatch" is its own kind ([OutboxKind.ESCALATE]), sent as a confirm, expedited. A slot answer is
         * never made here (slot answers are off in the service), so null.
         */
        fun outboxRow(r: Revision, nowUtcMs: Long): RevisionOutboxEntity? {
            val (kind, request) = when (r) {
                is Revision.Confirm -> (if (r.escalate) OutboxKind.ESCALATE else OutboxKind.CONFIRM) to
                    ConfirmationRequest(ConfirmationAction.CONFIRM, if (r.implicit) ConfirmationChannel.AUTO else r.via.channel())
                is Revision.Discard -> OutboxKind.DISCARD to ConfirmationRequest(ConfirmationAction.CANCEL, r.via.channel())
                is Revision.SlotAudio -> return null
            }
            return RevisionOutboxEntity(
                id = r.id.value, reportId = r.reportId.value, baseVersion = r.baseVersion, kind = kind,
                payloadJson = FieldVoiceJson.encodeToString(ConfirmationRequest.serializer(), request),
                createdUtcMs = nowUtcMs,
            )
        }

        private fun Revision.Via.channel() = when (this) {
            Revision.Via.VOICE -> ConfirmationChannel.VOICE
            Revision.Via.SCREEN, Revision.Via.NOTIFICATION -> ConfirmationChannel.SCREEN
        }

        /** A Room row as the coordinator's candidate; null when its stored JSON doesn't decode (logged by the caller). */
        fun candidate(e: ReportEntity): ReviewCandidate? = runCatching {
            val item = FieldVoiceJson.decodeFromString(ReviewItem.serializer(), e.payloadJson)
            ReviewCandidate(ReviewSubject.from(item), e.urgent, e.fetchedUtcMs, e.reviewAttempts)
        }.getOrNull()
    }
}
