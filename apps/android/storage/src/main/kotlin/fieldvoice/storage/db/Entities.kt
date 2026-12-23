package fieldvoice.storage.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger

// Room tables (08 §3.2). Enums are stored by constant name: renaming one needs a migration.
// Times: `*UtcMs` is wall clock for display and sorting; `*MonoNs` + `bootCount` are for alignment.
// The database is a local index; the Session package on disk is the source of truth for audio (08 §3.4).

enum class ShiftStatus { ACTIVE, ENDED, INTERRUPTED }
enum class ChunkStatus { WRITING, PART_CLOSED, ENCODED, UPLOADED }
enum class FileStatus { WRITTEN, UPLOADED }
enum class ReportStatus { DRAFT, NEEDS_REVIEW, AUTO_PENDING, CONFIRMED, DISCARDED, ACKNOWLEDGED, DISPATCHED, RESOLVED }

/** The phone's voice-review progress for a report (08 `ReviewState`; renamed: core-model's `ReviewState` is the server's). */
enum class VoiceReviewState { NONE, QUEUED_VOICE, ANNOUNCED, ASKED, DEFERRED, DONE }
enum class OutboxStatus { PENDING, SENDING, ACKED, CONFLICT, FAILED }

@Entity(tableName = "shift")
data class ShiftEntity(
    @PrimaryKey val id: String,                       // ULID
    val toolId: String,
    val userId: String,
    val deviceId: String,
    val startedUtcMs: Long,
    val startedMonoNs: Long,
    val bootCount: Int,
    val tz: String,
    val status: ShiftStatus,
    val endedUtcMs: Long? = null,
    val endReason: String? = null,
    val lastHeartbeatUtcMs: Long,
    val lastHeartbeatMonoNs: Long,
)

@Entity(
    tableName = "session",
    indices = [Index("status"), Index("shiftId"), Index(value = ["urgentHint", "createdUtcMs"])],
    foreignKeys = [ForeignKey(entity = ShiftEntity::class, parentColumns = ["id"], childColumns = ["shiftId"])],
)
data class SessionEntity(
    @PrimaryKey val id: String,                       // ULID == server session id
    val shiftId: String,
    val toolId: String,
    val purpose: SessionPurpose,
    val parentReportId: String? = null,               // slot answers (08 §6.2)
    val slot: String? = null,
    val trigger: Trigger,
    val status: SessionStatus,
    val statusChangedUtcMs: Long,
    val createdUtcMs: Long,
    val createdMonoNs: Long,
    val bootCount: Int,
    val epochStart: Int,
    val startFrame: Long,
    val endFrame: Long? = null,
    val durationMs: Long? = null,
    val endReason: EndReason? = null,
    val closingReason: EndReason? = null,
    val urgentHint: Boolean,
    val urgentServer: Boolean = false,
    val micRoute: String,
    val sampleRate: Int = 16_000,
    val codec: String = "flac",
    val dirPath: String,
    val bytesTotal: Long = 0,
    val chunkCount: Int = 0,
    val manifestSha256: String? = null,
    val serverAcked: Boolean = false,                 // PUT /sessions/{sid} accepted
    val committedUtcMs: Long? = null,
    val reportId: String? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
    val nextAttemptUtcMs: Long? = null,
    val leaseOwner: String? = null,                   // F4: in-service uploader vs WorkManager
    val leaseUntilUtcMs: Long? = null,
    val trashedUtcMs: Long? = null,
    val purgeAfterUtcMs: Long? = null,
    // T5.5 (10 §4.10): the finalize receipt, set only once its signature verified against the pinned org key.
    val receiptJws: String? = null,
    val ackedUtcMs: Long? = null,                     // a verified receipt arrived: the only thing that allows deletion
    val shreddedUtcMs: Long? = null,                  // data key and package deleted while the review was still open
    // T5.18 (07 §7): the metrics' starting points. When it was first sealed, and the manifest's end of speech.
    val sealedUtcMs: Long? = null,
    val speechEndUtcMs: Long? = null,
)

@Entity(
    tableName = "audio_chunk",
    primaryKeys = ["sessionId", "seq"],
    indices = [Index("status")],
    foreignKeys = [
        ForeignKey(entity = SessionEntity::class, parentColumns = ["id"], childColumns = ["sessionId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class AudioChunkEntity(
    val sessionId: String,
    val seq: Int,
    val epoch: Int,
    val startFrame: Long,
    val frames: Long,
    val status: ChunkStatus,
    val partPath: String? = null,
    val flacPath: String? = null,
    val bytes: Long? = null,
    val sha256: String? = null,                       // over the plaintext FLAC
    val uploadedUtcMs: Long? = null,
    val attempts: Int = 0,
)

@Entity(tableName = "session_file", primaryKeys = ["sessionId", "name"])
data class SessionFileEntity(
    val sessionId: String,
    val name: String,                                 // manifest.json | events.jsonl | trail.jsonl | draft.json
    val sha256: String,
    val bytes: Long,
    val status: FileStatus,
    val uploadedUtcMs: Long? = null,
)

@Entity(tableName = "trail_point", indices = [Index(value = ["bootCount", "tMonoNs"]), Index("shiftId")])
data class TrailPointEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val shiftId: String,
    val tMonoNs: Long,
    val bootCount: Int,
    val utcMs: Long,
    val lat: Double,
    val lon: Double,
    val accM: Float?,
    val altM: Double?,
    val vAccM: Float?,
    val speedMps: Float?,
    val bearingDeg: Float?,
    val bearingAccDeg: Float?,
    val provider: String,
    val approximate: Boolean,
    val mock: Boolean,
    val cumDistM: Double,
    val tier: Int,                                    // 0 RAW, 1 THINNED
    // Red team (hardened mode): the position and motion fields sealed to K_read (SealedColumns); the plain
    // ones above are then blank. Null: stored in the clear (baseline mode).
    val sealed: String? = null,
)

@Entity(tableName = "report", indices = [Index(value = ["sessionId"], unique = true), Index("reviewState")])
data class ReportEntity(
    @PrimaryKey val reportId: String,
    val sessionId: String,
    val version: Int,
    val reportType: String,
    val status: ReportStatus,
    val severity: Severity,
    val urgent: Boolean,
    val reviewPolicy: String,                         // serialized review policy
    val payloadJson: String,                          // full report JSON; hardened mode: sealed to K_read (SealedColumns)
    val fetchedUtcMs: Long,
    val reviewState: VoiceReviewState = VoiceReviewState.NONE,
    val reviewAttempts: Int = 0,
    val reviewDeadlineUtcMs: Long? = null,
)

@Entity(tableName = "revision_outbox", indices = [Index(value = ["reportId", "createdUtcMs"])])
data class RevisionOutboxEntity(
    @PrimaryKey val id: String,                       // RevisionId (ULID) == Idempotency-Key
    val reportId: String,
    val baseVersion: Int,
    val kind: String,                                 // confirm | discard | field | pin | words | slot_audio | escalate
    val payloadJson: String,
    val createdUtcMs: Long,
    val status: OutboxStatus = OutboxStatus.PENDING,
    val attempts: Int = 0,
    val lastError: String? = null,
    val resultVersion: Int? = null,
    /** CONFLICT only: the server's current report (its JSON) that this revision didn't rebase onto (T4.5, v2). */
    val conflictJson: String? = null,
)

/** A transcript check's progress (Rscribe T7.6, `submission_outbox.state`). */
enum class CheckState {
    /** The server's transcript is here and waits for the scouter's check. */
    AWAITING,
    /** Checked on the phone; to be sent. */
    PENDING,
    SENDING,
    /** The server took the check. */
    ACKED,
    /** The server stopped waiting (timed out, or checked elsewhere): nothing to send; correct the report instead. */
    EXPIRED,
    /** Refused for good; [SubmissionOutboxEntity.lastError] says why. */
    FAILED,
}

/**
 * One Session's transcript check (Rscribe T7.6): the server's transcript while it waits for the scouter,
 * then the checked words on their way to `POST /sessions/{sid}/submit`. One row per Session; the
 * WorkManager `SubmissionOutboxWorker` sends it.
 *
 * Content columns ([transcriptJson], [verifiedText], [editsJson]) are sealed in hardened mode, as a
 * draft transcript's are. [idempotencyKey] is fixed at submit, so every retry is the same request.
 */
@Entity(tableName = "submission_outbox", indices = [Index("state")])
data class SubmissionOutboxEntity(
    @PrimaryKey val sessionId: String,
    /** The server's `SessionTranscript` JSON as last fetched. */
    val transcriptJson: String,
    /** When the server stops waiting (`due_at`); null for an urgent Session, checked after its report. */
    val dueUtcMs: Long?,
    val fetchedUtcMs: Long,
    val state: CheckState = CheckState.AWAITING,
    val verifiedText: String? = null,
    /** `WordEdit`s, a JSON array. */
    val editsJson: String? = null,
    /** The photos kept, a JSON array of ids. */
    val photoIdsJson: String? = null,
    val idempotencyKey: String? = null,
    val submittedUtcMs: Long? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
    /** The voice path's progress (read back while driving), as a report's. */
    val voiceState: VoiceReviewState = VoiceReviewState.NONE,
    val voiceAttempts: Int = 0,
)

@Entity(tableName = "draft_transcript")
data class DraftTranscriptEntity(
    @PrimaryKey val sessionId: String,
    val engine: String,
    val modelId: String,
    val text: String,
    val wordsJson: String,
    val createdUtcMs: Long,
)

/** A draft's text alone (the queue's preview line, T5.17). */
data class DraftText(val sessionId: String, val text: String)

@Entity(tableName = "push_token")
data class PushTokenEntity(
    @PrimaryKey val id: Int = 1,
    val token: String,
    val registeredUtcMs: Long?,
    val serverAck: Boolean,
)

/**
 * One measurement waiting to be exported (T5.18): kept here so metrics taken offline, or before a process
 * death, still go out once the phone is online. [metric] is a `PhoneMetric` constant name and [attrsJson]
 * a JSON object of booleans; nothing else fits (core-model `MetricPoint`).
 */
@Entity(tableName = "metric_point", indices = [Index("utcMs")])
data class MetricPointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val metric: String,
    val value: Double,
    val attrsJson: String,
    val utcMs: Long,
)

/**
 * Nearby faults as the server last listed them (plan 14 T6.12, 15 APP-FLT-2), so the fault screen works with
 * no signal. [json] is the `HazardFlag` wire object; the columns are what the phone sorts and filters on.
 * Replaced as a whole by each successful refresh.
 */
@Entity(tableName = "fault_cache")
data class FaultCacheEntity(
    @PrimaryKey val id: String,
    val json: String,
    val lat: Double,
    val lon: Double,
    val status: String,
    val fetchedUtcMs: Long,
)

/**
 * The last crew alerts the server listed near the worker (plan 14 T6.15), kept for offline use like
 * [FaultCacheEntity]. [expiresUtcMs] lets the phone drop an expired alert without asking the server.
 */
@Entity(tableName = "crew_alert_cache")
data class CrewAlertCacheEntity(
    @PrimaryKey val id: String,
    val json: String,
    val expiresUtcMs: Long,
    val fetchedUtcMs: Long,
)

/**
 * The crew's work orders as the server last listed them (plan 14 T6.19), so the ETR countdown and its
 * reminders keep going without signal. [etrUtcMs] is null when no ETR is set.
 */
@Entity(tableName = "work_order_cache")
data class WorkOrderCacheEntity(
    @PrimaryKey val id: String,
    val json: String,
    val etrUtcMs: Long?,
    val fetchedUtcMs: Long,
)

/**
 * The last day's briefing the server gave (plan 14 T6.35): open faults, critical loads and crew alerts around
 * the crew's work, so the briefing screen still shows it without signal. One row ([id] is always 0).
 */
@Entity(tableName = "briefing_cache")
data class BriefingCacheEntity(
    @PrimaryKey val id: Int = 0,
    val json: String,
    val fetchedUtcMs: Long,
)


/**
 * A photo the worker took (plan 14 T6.10), queued until the server has it. The image itself is an encrypted
 * file under its own key ([fieldvoice.storage.PhotoFiles]); this row holds what the signed manifest says.
 * [state]: `pending` (waiting to go up), `sent` (the server stored it; file and key deleted), `refused` (the
 * server will never take it, [lastError] says why; file and key deleted). [pairOf] is fixed at the first
 * attempt, so every retry signs the same manifest.
 */
@Entity(tableName = "photo", indices = [Index("flagId"), Index("state")])
data class PhotoEntity(
    @PrimaryKey val id: String,
    val flagId: String?,
    val sessionId: String?,
    val kind: String,
    val contentType: String,
    val sha256: String,
    val size: Long,
    val takenAtUtcMs: Long,
    val lat: Double,
    val lon: Double,
    val accM: Double?,
    val createdUtcMs: Long,
    val state: String = STATE_PENDING,
    val pairOf: String? = null,
    val pairResolved: Boolean = false,
    val attempts: Int = 0,
    val lastError: String? = null,
    val sentUtcMs: Long? = null,
    /** `photo` or `drawing` (T6.11): a drawing is a PNG of marks over the photo [drawingOf]. */
    @ColumnInfo(defaultValue = "photo") val layer: String = LAYER_PHOTO,
    val drawingOf: String? = null,
) {
    companion object {
        const val LAYER_PHOTO = "photo"
        const val LAYER_DRAWING = "drawing"
        const val STATE_PENDING = "pending"
        const val STATE_SENT = "sent"
        const val STATE_REFUSED = "refused"
    }
}

/**
 * A dispatch message to this scouter (Rscribe T7.17), from the server's inbox (`GET /devices/{id}/messages`).
 * The phone notes each step here first ([deliveredUtcMs] when stored, [spokenUtcMs] when the speech scheduler
 * finished it, [ackedUtcMs] by voice or button, [reply]); [receiptDirty] says the server hasn't been told, and
 * the sender posts the whole receipt (the server keeps each step once, so a repeat is harmless). [rev] goes up
 * with each local change, so a post that raced a newer change doesn't clear the flag.
 *
 * Not sealed in hardened mode, like the work-order and briefing caches: a sealed row can't be opened while the
 * phone is locked, and a message must be said then. Pruned a week after it was acknowledged or expired.
 */
@Entity(tableName = "dispatch_message", indices = [Index("createdUtcMs"), Index("receiptDirty")])
data class DispatchMessageEntity(
    @PrimaryKey val id: String,
    /** The server's `created_at`. */
    val createdUtcMs: Long,
    val fromName: String?,
    val crewName: String?,
    val text: String,
    val urgent: Boolean,
    val flagId: String? = null,
    val reportId: String? = null,
    val workOrderId: String? = null,
    val expiresUtcMs: Long? = null,
    /** When this phone stored it. */
    val receivedUtcMs: Long,
    val deliveredUtcMs: Long? = null,
    val spokenUtcMs: Long? = null,
    val ackedUtcMs: Long? = null,
    /** `voice` or `button`, with [ackedUtcMs]. */
    val ackVia: String? = null,
    val reply: String? = null,
    val receiptDirty: Boolean = false,
    val rev: Int = 0,
    val attempts: Int = 0,
    val lastError: String? = null,
)
