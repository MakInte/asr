package fieldvoice.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.SessionStatus
import kotlinx.coroutines.flow.Flow

// DAOs (08 §3.3). Status changes go through SessionRepository.transition(), never a plain update.

@Dao
interface SessionDao {
    /** Sessions not yet finalized at the server, and when the oldest was made (T6.21: counts for support). */
    @Query("SELECT COUNT(*) AS n, MIN(createdUtcMs) AS oldestUtcMs FROM session WHERE status IN ('RECORDING','CLOSING','SEALED','UPLOADING')")
    suspend fun pendingUpload(): PendingCount

    /** Returns -1 if the row already exists (Session creation is idempotent). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(s: SessionEntity): Long

    /**
     * The compare-and-set of 08 §3.1, with the patch applied in the same statement. Patch fields are
     * set only when non-null. Entering TRASHED stamps `trashedUtcMs` and the 24 h purge time; leaving
     * TRASHED clears both; entering PURGED clears the purge time. With [leaseOwner] the row must
     * also be leased to that owner and the lease not expired (a stale uploader can't move it).
     */
    @Query(
        """UPDATE session SET
             status = :to,
             statusChangedUtcMs = :now,
             endFrame = COALESCE(:endFrame, endFrame),
             durationMs = COALESCE(:durationMs, durationMs),
             endReason = COALESCE(:endReason, endReason),
             closingReason = COALESCE(:closingReason, closingReason),
             manifestSha256 = COALESCE(:manifestSha256, manifestSha256),
             committedUtcMs = COALESCE(:committedUtcMs, committedUtcMs),
             reportId = COALESCE(:reportId, reportId),
             lastError = COALESCE(:lastError, lastError),
             receiptJws = COALESCE(:receiptJws, receiptJws),
             ackedUtcMs = COALESCE(:ackedUtcMs, ackedUtcMs),
             trashedUtcMs = CASE WHEN :to = 'TRASHED' THEN :now
                                 WHEN status = 'TRASHED' THEN NULL ELSE trashedUtcMs END,
             purgeAfterUtcMs = CASE WHEN :to = 'TRASHED' THEN :trashPurgeAt
                                    WHEN :to = 'PURGED' OR status = 'TRASHED' THEN NULL
                                    ELSE COALESCE(:purgeAfterUtcMs, purgeAfterUtcMs) END
           WHERE id = :id AND status IN (:from)
             AND (:leaseOwner IS NULL OR (leaseOwner = :leaseOwner AND leaseUntilUtcMs >= :now))""",
    )
    suspend fun cas(
        id: String,
        from: List<SessionStatus>,
        to: SessionStatus,
        now: Long,
        trashPurgeAt: Long,
        leaseOwner: String?,
        endFrame: Long?,
        durationMs: Long?,
        endReason: EndReason?,
        closingReason: EndReason?,
        manifestSha256: String?,
        committedUtcMs: Long?,
        reportId: String?,
        lastError: String?,
        purgeAfterUtcMs: Long?,
        receiptJws: String?,
        ackedUtcMs: Long?,
    ): Int

    @Query("SELECT * FROM session WHERE id = :id")
    suspend fun get(id: String): SessionEntity?

    /** T5.18: the first seal's time and end of speech; a later (recovery) seal keeps them. */
    @Query(
        """UPDATE session SET sealedUtcMs = COALESCE(sealedUtcMs, :sealedUtcMs),
             speechEndUtcMs = COALESCE(speechEndUtcMs, :speechEndUtcMs) WHERE id = :id""",
    )
    suspend fun setTiming(id: String, sealedUtcMs: Long, speechEndUtcMs: Long?): Int

    @Query("SELECT * FROM session WHERE status IN ('RECORDING','CLOSING')")
    suspend fun openSessions(): List<SessionEntity>

    @Query(
        """SELECT * FROM session WHERE status IN ('SEALED','UPLOADING','RECORDING')
             AND (leaseUntilUtcMs IS NULL OR leaseUntilUtcMs < :now)
           ORDER BY urgentHint DESC, createdUtcMs ASC""",
    )
    suspend fun uploadable(now: Long): List<SessionEntity>

    /** Takes a free or expired lease, or extends one this owner already holds (08 §3.3). */
    @Query(
        """UPDATE session SET leaseOwner = :owner, leaseUntilUtcMs = :until
           WHERE id = :id AND status IN ('SEALED','UPLOADING','RECORDING')
             AND (leaseUntilUtcMs IS NULL OR leaseUntilUtcMs < :now OR leaseOwner = :owner)""",
    )
    suspend fun acquireLease(id: String, owner: String, now: Long, until: Long): Int

    /** Extends a lease only while it is still held: a lapsed lease may already belong to someone else. */
    @Query(
        """UPDATE session SET leaseUntilUtcMs = :until
           WHERE id = :id AND leaseOwner = :owner AND leaseUntilUtcMs >= :now""",
    )
    suspend fun renewLease(id: String, owner: String, now: Long, until: Long): Int

    @Query("UPDATE session SET leaseOwner = NULL, leaseUntilUtcMs = NULL WHERE id = :id AND leaseOwner = :owner")
    suspend fun releaseLease(id: String, owner: String): Int

    /**
     * The server holds `open.json`. [urgentSent]: whether that PUT carried the urgent hint. If the row turned
     * urgent while the PUT was in flight it stays unacknowledged, so the next run sends the hint (T3.6).
     */
    @Query("UPDATE session SET serverAcked = 1 WHERE id = :id AND (urgentHint = 0 OR :urgentSent)")
    suspend fun markServerAcked(id: String, urgentSent: Boolean): Int

    /**
     * The urgent hint arrived after the Session started (T3.6, 12 R7). A row that wasn't urgent yet is
     * unacknowledged again, so the uploader repeats `PUT /sessions/{sid}` with `urgent_hint` (the server
     * upgrades the open Session). Idempotent. SQLite evaluates the SET expressions on the old row.
     */
    @Query("UPDATE session SET serverAcked = CASE WHEN urgentHint = 1 THEN serverAcked ELSE 0 END, urgentHint = 1 WHERE id = :id")
    suspend fun markUrgent(id: String): Int

    /** The server judged the report urgent although the phone sent no hint (08 §3.2 `urgentServer`, T4.2). */
    @Query("UPDATE session SET urgentServer = 1 WHERE id = :id AND urgentServer = 0")
    suspend fun markUrgentServer(id: String): Int

    /** A Session adopted after enrolment (T2.6) has a rewritten manifest; only sealed rows carry one. */
    @Query("UPDATE session SET manifestSha256 = :sha WHERE id = :id AND manifestSha256 IS NOT NULL")
    suspend fun setManifestSha256(id: String, sha: String): Int

    /** Every Session in [statuses], urgent first, then oldest (leased or not). */
    @Query("SELECT * FROM session WHERE status IN (:statuses) ORDER BY urgentHint DESC, createdUtcMs ASC")
    suspend fun inStatus(statuses: List<SessionStatus>): List<SessionEntity>

    @Query(
        """UPDATE session SET attempts = attempts + 1, lastError = :error, nextAttemptUtcMs = :nextAttemptUtcMs
           WHERE id = :id""",
    )
    suspend fun recordAttempt(id: String, error: String?, nextAttemptUtcMs: Long?): Int

    /** Recomputes the chunk totals from `audio_chunk` (idempotent; called after a chunk is recorded). */
    @Query(
        """UPDATE session SET
             chunkCount = (SELECT COUNT(*) FROM audio_chunk WHERE sessionId = :id AND status IN ('ENCODED','UPLOADED')),
             bytesTotal = (SELECT COALESCE(SUM(bytes), 0) FROM audio_chunk WHERE sessionId = :id AND status IN ('ENCODED','UPLOADED'))
           WHERE id = :id""",
    )
    suspend fun refreshChunkTotals(id: String): Int

    @Query("SELECT * FROM session WHERE status = 'UPLOADED' AND reportId IS NULL")
    suspend fun awaitingResult(): List<SessionEntity>

    @Query("SELECT * FROM session WHERE status NOT IN ('PURGED') ORDER BY createdUtcMs DESC")
    fun observeQueue(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM session WHERE purgeAfterUtcMs IS NOT NULL AND purgeAfterUtcMs < :now")
    suspend fun purgeDue(now: Long): List<SessionEntity>

    /**
     * Acked Sessions whose local copy is due (10 §4.10, T5.5): DONE (the report is settled), or acked
     * before [cutoff] and not shredded yet. A row with no verified receipt is never returned.
     */
    @Query(
        """SELECT * FROM session WHERE ackedUtcMs IS NOT NULL AND receiptJws IS NOT NULL
             AND (status = 'DONE'
                  OR (status IN ('UPLOADED','RESULT_READY','REVIEWING') AND shreddedUtcMs IS NULL AND ackedUtcMs < :cutoff))""",
    )
    suspend fun ackedDue(cutoff: Long): List<SessionEntity>

    /** The package of an acked Session is gone while its review is still open (T5.5). */
    @Query("UPDATE session SET shreddedUtcMs = :now WHERE id = :id AND ackedUtcMs IS NOT NULL AND shreddedUtcMs IS NULL")
    suspend fun markShredded(id: String, now: Long): Int

    /** PURGED tombstones older than [cutoff] (08 §3.1: kept 30 days). Chunk rows cascade. */
    @Query("DELETE FROM session WHERE status = 'PURGED' AND statusChangedUtcMs < :cutoff")
    suspend fun deleteTombstones(cutoff: Long): Int

    @Query("SELECT id FROM session WHERE status = 'PURGED' AND statusChangedUtcMs < :cutoff")
    suspend fun tombstonesBefore(cutoff: Long): List<String>
}

@Dao
interface ChunkDao {
    @Upsert
    suspend fun upsert(c: AudioChunkEntity)

    @Query("SELECT * FROM audio_chunk WHERE sessionId = :id AND seq = :seq")
    suspend fun get(id: String, seq: Int): AudioChunkEntity?

    @Query("SELECT * FROM audio_chunk WHERE sessionId = :id ORDER BY seq")
    suspend fun all(id: String): List<AudioChunkEntity>

    @Query("SELECT * FROM audio_chunk WHERE sessionId = :id AND status = 'ENCODED' ORDER BY seq")
    suspend fun pendingUpload(id: String): List<AudioChunkEntity>

    /** Chunks written but not yet uploaded (T6.21: counts for support). */
    @Query("SELECT COUNT(*) FROM audio_chunk WHERE status IN ('PART_CLOSED','ENCODED')")
    suspend fun notUploaded(): Int

    @Query("SELECT * FROM audio_chunk WHERE status = 'PART_CLOSED'")
    suspend fun unencoded(): List<AudioChunkEntity>

    @Query("UPDATE audio_chunk SET status = 'UPLOADED', uploadedUtcMs = :now WHERE sessionId = :id AND seq = :seq AND status = 'ENCODED'")
    suspend fun markUploaded(id: String, seq: Int, now: Long): Int
}

@Dao
interface SessionFileDao {
    @Upsert
    suspend fun upsert(f: SessionFileEntity)

    @Query("SELECT * FROM session_file WHERE sessionId = :id ORDER BY name")
    suspend fun all(id: String): List<SessionFileEntity>

    @Query("SELECT * FROM session_file WHERE sessionId = :id AND name = :name")
    suspend fun get(id: String, name: String): SessionFileEntity?

    @Query("UPDATE session_file SET status = 'UPLOADED', uploadedUtcMs = :now WHERE sessionId = :id AND name = :name")
    suspend fun markUploaded(id: String, name: String, now: Long): Int

    @Query("DELETE FROM session_file WHERE sessionId IN (:ids)")
    suspend fun deleteFor(ids: List<String>): Int
}

@Dao
interface TrailDao {
    @Insert
    suspend fun insert(p: TrailPointEntity): Long

    @Query("SELECT * FROM trail_point WHERE bootCount = :boot AND tMonoNs BETWEEN :from AND :to ORDER BY tMonoNs")
    suspend fun slice(boot: Int, from: Long, to: Long): List<TrailPointEntity>

    @Query("SELECT * FROM trail_point WHERE tier = 0 AND bootCount = :boot AND tMonoNs < :before ORDER BY tMonoNs")
    suspend fun rawBefore(boot: Int, before: Long): List<TrailPointEntity>

    @Query("DELETE FROM trail_point WHERE rowId IN (:ids)")
    suspend fun delete(ids: List<Long>)

    @Query("UPDATE trail_point SET tier = 1 WHERE rowId IN (:ids)")
    suspend fun markThinned(ids: List<Long>)

    @Query("DELETE FROM trail_point WHERE utcMs < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long)

    /** Fixes stored in the clear (hardened mode seals them, SessionRepository.sealPlaintext). */
    @Query("SELECT * FROM trail_point WHERE sealed IS NULL")
    suspend fun unsealed(): List<TrailPointEntity>

    @Update
    suspend fun update(p: TrailPointEntity): Int
}

@Dao
interface ReportDao {
    @Query("SELECT * FROM report WHERE reportId = :id")
    suspend fun get(id: String): ReportEntity?

    /** Use [fieldvoice.storage.db.SessionRepository.storeReport]: it refuses an older version. */
    @Upsert
    suspend fun upsert(r: ReportEntity)

    @Query("SELECT * FROM report WHERE reviewState IN ('NONE','QUEUED_VOICE','DEFERRED') AND status = 'NEEDS_REVIEW'")
    fun observeNeedingReview(): Flow<List<ReportEntity>>

    @Query("SELECT * FROM report WHERE reportId = :id")
    fun observe(id: String): Flow<ReportEntity?>

    @Query("SELECT * FROM report")
    fun observeAll(): Flow<List<ReportEntity>>

    @Query("UPDATE report SET reviewState = :st, reviewAttempts = reviewAttempts + 1 WHERE reportId = :id")
    suspend fun setReview(id: String, st: VoiceReviewState): Int

    /** The voice review queue (T4.4): needing review, not yet left for the screen or done. */
    @Query("SELECT * FROM report WHERE status = 'NEEDS_REVIEW' AND reviewState IN ('NONE','QUEUED_VOICE','ANNOUNCED') ORDER BY fetchedUtcMs")
    fun observeVoiceQueue(): Flow<List<ReportEntity>>

    /** [setReview] without counting a voicing. */
    @Query("UPDATE report SET reviewState = :st WHERE reportId = :id")
    suspend fun setReviewState(id: String, st: VoiceReviewState): Int

    @Query("SELECT * FROM report")
    suspend fun all(): List<ReportEntity>

    /** Rewrites the payload alone (hardened mode seals it in place; nothing else may change). */
    @Query("UPDATE report SET payloadJson = :payloadJson WHERE reportId = :id")
    suspend fun setPayload(id: String, payloadJson: String): Int

    /** The phone's outcome for a report until the server's next version says otherwise. */
    @Query("UPDATE report SET status = :status, reviewState = :st WHERE reportId = :id")
    suspend fun resolve(id: String, status: ReportStatus, st: VoiceReviewState): Int
}

@Dao
interface RevisionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(r: RevisionOutboxEntity): Long

    @Query("SELECT COUNT(*) FROM revision_outbox WHERE status IN ('PENDING','SENDING')")
    suspend fun pendingCount(): Int

    @Query("SELECT * FROM revision_outbox WHERE status IN ('PENDING','SENDING') ORDER BY createdUtcMs")
    suspend fun pending(): List<RevisionOutboxEntity>

    @Query("UPDATE revision_outbox SET status = :st, attempts = attempts + 1, lastError = :err, resultVersion = :v WHERE id = :id")
    suspend fun update(id: String, st: OutboxStatus, err: String?, v: Int?): Int

    @Query("SELECT * FROM revision_outbox WHERE id = :id")
    suspend fun get(id: String): RevisionOutboxEntity?

    /** A report's revisions in the order they were made (the outbox is FIFO per report, 08 §6.5). */
    @Query("SELECT * FROM revision_outbox WHERE reportId = :reportId ORDER BY createdUtcMs, id")
    suspend fun forReport(reportId: String): List<RevisionOutboxEntity>

    /** Not yet settled with the server: still to send, or waiting for the user after a conflict. */
    @Query("SELECT COUNT(*) FROM revision_outbox WHERE reportId = :reportId AND status IN ('PENDING','SENDING','CONFLICT')")
    suspend fun unsent(reportId: String): Int

    @Query("UPDATE revision_outbox SET status = 'SENDING', attempts = attempts + 1 WHERE id = :id AND status IN ('PENDING','SENDING')")
    suspend fun markSending(id: String): Int

    /** Back to PENDING after a transient failure (the attempt was already counted). */
    @Query("UPDATE revision_outbox SET status = 'PENDING', lastError = :err WHERE id = :id AND status = 'SENDING'")
    suspend fun retryLater(id: String, err: String?): Int

    @Query("UPDATE revision_outbox SET status = :st, lastError = :err, resultVersion = :v, conflictJson = :conflict WHERE id = :id")
    suspend fun settle(id: String, st: OutboxStatus, err: String?, v: Int?, conflict: String?): Int

    /** Unsent revisions of [reportId] made against [from] now go against [to] (a rebase, 08 §6.5). */
    @Query("UPDATE revision_outbox SET baseVersion = :to WHERE reportId = :reportId AND baseVersion = :from AND status IN ('PENDING','SENDING')")
    suspend fun rebase(reportId: String, from: Int, to: Int): Int

    @Query("SELECT * FROM revision_outbox")
    suspend fun all(): List<RevisionOutboxEntity>

    /** Rewrites the two JSON columns alone (hardened mode seals them in place). */
    @Query("UPDATE revision_outbox SET payloadJson = :payloadJson, conflictJson = :conflictJson WHERE id = :id")
    suspend fun setJson(id: String, payloadJson: String, conflictJson: String?): Int

    @Query("SELECT * FROM revision_outbox ORDER BY createdUtcMs, id")
    fun observeAll(): Flow<List<RevisionOutboxEntity>>

    @Query("SELECT * FROM revision_outbox WHERE reportId = :reportId ORDER BY createdUtcMs, id")
    fun observeForReport(reportId: String): Flow<List<RevisionOutboxEntity>>

    @Query("SELECT * FROM revision_outbox WHERE status = 'CONFLICT' ORDER BY createdUtcMs")
    fun observeConflicts(): Flow<List<RevisionOutboxEntity>>
}

/** Transcript checks (Rscribe T7.6). Every state change is a compare-and-set on the row's state. */
@Dao
interface SubmissionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: SubmissionOutboxEntity): Long

    /** A newer copy of the server's transcript, while the check still waits for the scouter. */
    @Query("UPDATE submission_outbox SET transcriptJson = :json, dueUtcMs = :dueUtcMs, fetchedUtcMs = :at WHERE sessionId = :sid AND state = 'AWAITING'")
    suspend fun refresh(sid: String, json: String, dueUtcMs: Long?, at: Long): Int

    @Query("SELECT * FROM submission_outbox WHERE sessionId = :sid")
    suspend fun get(sid: String): SubmissionOutboxEntity?

    @Query("SELECT * FROM submission_outbox WHERE sessionId = :sid")
    fun observe(sid: String): Flow<SubmissionOutboxEntity?>

    @Query("SELECT * FROM submission_outbox ORDER BY fetchedUtcMs")
    fun observeAll(): Flow<List<SubmissionOutboxEntity>>

    @Query("SELECT * FROM submission_outbox")
    suspend fun all(): List<SubmissionOutboxEntity>

    /** The scouter's check: AWAITING → PENDING with its words, photos and Idempotency-Key. */
    @Query(
        """UPDATE submission_outbox SET state = 'PENDING', verifiedText = :text, editsJson = :edits, photoIdsJson = :photos,
           idempotencyKey = :key, submittedUtcMs = :at, voiceState = 'DONE' WHERE sessionId = :sid AND state = 'AWAITING'""",
    )
    suspend fun submit(sid: String, text: String, edits: String, photos: String, key: String, at: Long): Int

    @Query("SELECT * FROM submission_outbox WHERE state IN ('PENDING','SENDING') ORDER BY submittedUtcMs")
    suspend fun pending(): List<SubmissionOutboxEntity>

    @Query("SELECT COUNT(*) FROM submission_outbox WHERE state IN ('PENDING','SENDING')")
    suspend fun pendingCount(): Int

    @Query("UPDATE submission_outbox SET state = 'SENDING', attempts = attempts + 1 WHERE sessionId = :sid AND state IN ('PENDING','SENDING')")
    suspend fun markSending(sid: String): Int

    /** Back to PENDING after a transient failure (the attempt was already counted). */
    @Query("UPDATE submission_outbox SET state = 'PENDING', lastError = :err WHERE sessionId = :sid AND state = 'SENDING'")
    suspend fun retryLater(sid: String, err: String?): Int

    /** A sent check's outcome: ACKED, EXPIRED or FAILED. */
    @Query("UPDATE submission_outbox SET state = :st, lastError = :err WHERE sessionId = :sid AND state IN ('PENDING','SENDING')")
    suspend fun settle(sid: String, st: CheckState, err: String?): Int

    /** The server no longer waits for a check the scouter hasn't made. */
    @Query("UPDATE submission_outbox SET state = 'EXPIRED', lastError = :err WHERE sessionId = :sid AND state = 'AWAITING'")
    suspend fun expire(sid: String, err: String?): Int

    /** Checks the voice path may read out: waiting, not yet left for the screen or done. */
    @Query("SELECT * FROM submission_outbox WHERE state = 'AWAITING' AND voiceState IN ('NONE','QUEUED_VOICE','ANNOUNCED') ORDER BY fetchedUtcMs")
    fun observeVoiceQueue(): Flow<List<SubmissionOutboxEntity>>

    @Query("UPDATE submission_outbox SET voiceState = :st, voiceAttempts = voiceAttempts + 1 WHERE sessionId = :sid")
    suspend fun voiced(sid: String, st: VoiceReviewState): Int

    @Query("UPDATE submission_outbox SET voiceState = :st WHERE sessionId = :sid")
    suspend fun setVoiceState(sid: String, st: VoiceReviewState): Int

    /** Rewrites the content columns alone (hardened mode seals them in place). */
    @Query("UPDATE submission_outbox SET transcriptJson = :transcriptJson, verifiedText = :verifiedText, editsJson = :editsJson WHERE sessionId = :sid")
    suspend fun setContent(sid: String, transcriptJson: String, verifiedText: String?, editsJson: String?): Int

    /** The check is the Session's words: it goes with the audio (as the draft transcript). */
    @Query("DELETE FROM submission_outbox WHERE sessionId = :sid")
    suspend fun delete(sid: String): Int
}

@Dao
interface ShiftDao {
    @Upsert
    suspend fun upsert(s: ShiftEntity)

    @Query("SELECT * FROM shift WHERE id = :id")
    suspend fun get(id: String): ShiftEntity?

    @Query("UPDATE shift SET lastHeartbeatUtcMs = :utc, lastHeartbeatMonoNs = :mono WHERE id = :id")
    suspend fun heartbeat(id: String, utc: Long, mono: Long): Int

    @Query("UPDATE shift SET status = :status, endedUtcMs = :utc, endReason = :reason WHERE id = :id AND status = 'ACTIVE'")
    suspend fun end(id: String, status: ShiftStatus, utc: Long, reason: String?): Int

    @Query("SELECT * FROM shift WHERE status = 'ACTIVE'")
    suspend fun active(): List<ShiftEntity>

    /** Shifts that ended (or were interrupted) before [cutoff]. */
    @Query("SELECT * FROM shift WHERE status != 'ACTIVE' AND endedUtcMs IS NOT NULL AND endedUtcMs < :cutoff")
    suspend fun endedBefore(cutoff: Long): List<ShiftEntity>
}

@Dao
interface DraftTranscriptDao {
    @Upsert
    suspend fun upsert(d: DraftTranscriptEntity)

    @Query("SELECT * FROM draft_transcript WHERE sessionId = :id")
    suspend fun get(id: String): DraftTranscriptEntity?

    @Query("SELECT * FROM draft_transcript WHERE sessionId = :id")
    fun observe(id: String): Flow<DraftTranscriptEntity?>

    /** Every draft's text, for the queue's preview line (T5.17); the words stay in the table. */
    @Query("SELECT sessionId, text FROM draft_transcript")
    fun observeTexts(): Flow<List<DraftText>>

    @Query("SELECT * FROM draft_transcript")
    suspend fun all(): List<DraftTranscriptEntity>

    /** The on-device transcript is the Session's words: it goes with the audio (T5.5). */
    @Query("DELETE FROM draft_transcript WHERE sessionId = :id")
    suspend fun delete(id: String): Int
}

@Dao
interface PushTokenDao {
    @Upsert
    suspend fun upsert(t: PushTokenEntity)

    @Query("SELECT * FROM push_token WHERE id = 1")
    suspend fun get(): PushTokenEntity?

    /** The server stored [token]; a newer token that arrived meanwhile stays unacknowledged. */
    @Query("UPDATE push_token SET serverAck = 1, registeredUtcMs = :now WHERE id = 1 AND token = :token")
    suspend fun markAcked(token: String, now: Long): Int
}

@Dao
interface MetricPointDao {
    @Insert
    suspend fun insert(p: MetricPointEntity): Long

    @Query("SELECT * FROM metric_point ORDER BY id LIMIT :limit")
    suspend fun oldest(limit: Int): List<MetricPointEntity>

    @Query("DELETE FROM metric_point WHERE id IN (:ids)")
    suspend fun delete(ids: List<Long>): Int

    @Query("SELECT COUNT(*) FROM metric_point")
    suspend fun count(): Int

    /** Keeps the newest [keep] rows: a phone offline for weeks drops its oldest measurements, never its reports. */
    @Query("DELETE FROM metric_point WHERE id NOT IN (SELECT id FROM metric_point ORDER BY id DESC LIMIT :keep)")
    suspend fun trim(keep: Int): Int
}

@Dao
interface FaultCacheDao {
    @Query("SELECT * FROM fault_cache")
    suspend fun all(): List<FaultCacheEntity>

    @Query("DELETE FROM fault_cache")
    suspend fun clear()

    @Upsert
    suspend fun upsert(rows: List<FaultCacheEntity>)

    /** One fault changed on this phone (a status move): keep the cache in step until the next refresh. */
    @Upsert
    suspend fun upsert(row: FaultCacheEntity)

    @Transaction
    suspend fun replaceAll(rows: List<FaultCacheEntity>) {
        clear()
        upsert(rows)
    }
}

@Dao
interface PhotoDao {
    @Insert
    suspend fun insert(row: PhotoEntity)

    @Query("SELECT * FROM photo WHERE id = :id")
    suspend fun get(id: String): PhotoEntity?

    @Query("SELECT * FROM photo WHERE state = 'pending' ORDER BY createdUtcMs")
    suspend fun pending(): List<PhotoEntity>

    /** A fault's photos from this phone, newest first. */
    @Query("SELECT * FROM photo WHERE flagId = :flagId ORDER BY createdUtcMs DESC")
    suspend fun forFlag(flagId: String): List<PhotoEntity>

    /** A Session's photos (T7.7), oldest first, drawings included. */
    @Query("SELECT * FROM photo WHERE sessionId = :sid ORDER BY createdUtcMs")
    fun observeForSession(sid: String): Flow<List<PhotoEntity>>

    @Query("SELECT * FROM photo WHERE sessionId = :sid ORDER BY createdUtcMs")
    suspend fun forSession(sid: String): List<PhotoEntity>

    @Query("SELECT * FROM photo WHERE id IN (:ids)")
    suspend fun byIds(ids: List<String>): List<PhotoEntity>

    @Query("UPDATE photo SET pairOf = :pairOf, pairResolved = 1 WHERE id = :id")
    suspend fun resolvePair(id: String, pairOf: String?)

    @Query("UPDATE photo SET attempts = attempts + 1, lastError = :error WHERE id = :id")
    suspend fun attempted(id: String, error: String?)

    @Query("UPDATE photo SET state = 'sent', sentUtcMs = :at, lastError = NULL WHERE id = :id")
    suspend fun sent(id: String, at: Long)

    @Query("UPDATE photo SET state = 'refused', lastError = :error WHERE id = :id")
    suspend fun refused(id: String, error: String)

    @Query("SELECT COUNT(*) FROM photo WHERE state = 'pending'")
    suspend fun pendingCount(): Int

    /** Rows whose photo is done with (sent or refused) and older than [beforeUtcMs]; their files are gone already. */
    @Query("DELETE FROM photo WHERE state != 'pending' AND createdUtcMs < :beforeUtcMs")
    suspend fun prune(beforeUtcMs: Long): Int
}

/** A count and the oldest row's creation time (null when there are none). */
data class PendingCount(val n: Int, val oldestUtcMs: Long?)

@Dao
interface CrewAlertCacheDao {
    @Query("SELECT * FROM crew_alert_cache")
    suspend fun all(): List<CrewAlertCacheEntity>

    @Query("DELETE FROM crew_alert_cache")
    suspend fun clear()

    @Upsert
    suspend fun upsert(rows: List<CrewAlertCacheEntity>)

    /** One alert reported or cleared on this phone: keep the cache in step until the next refresh. */
    @Upsert
    suspend fun upsert(row: CrewAlertCacheEntity)

    @Query("DELETE FROM crew_alert_cache WHERE id = :id")
    suspend fun delete(id: String)

    @Transaction
    suspend fun replaceAll(rows: List<CrewAlertCacheEntity>) {
        clear()
        upsert(rows)
    }
}

@Dao
interface BriefingCacheDao {
    @Query("SELECT * FROM briefing_cache WHERE id = 0")
    suspend fun get(): BriefingCacheEntity?

    @Upsert
    suspend fun put(row: BriefingCacheEntity)

    @Query("DELETE FROM briefing_cache")
    suspend fun clear()
}

@Dao
interface WorkOrderCacheDao {
    @Query("SELECT * FROM work_order_cache")
    suspend fun all(): List<WorkOrderCacheEntity>

    @Query("DELETE FROM work_order_cache")
    suspend fun clear()

    @Upsert
    suspend fun upsert(rows: List<WorkOrderCacheEntity>)

    /** One work order changed on this phone (its ETR): keep the cache in step until the next refresh. */
    @Upsert
    suspend fun upsert(row: WorkOrderCacheEntity)

    @Transaction
    suspend fun replaceAll(rows: List<WorkOrderCacheEntity>) {
        clear()
        upsert(rows)
    }
}

@Dao
interface DispatchMessageDao {
    /** A message already stored keeps its row (and its local steps): -1. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: DispatchMessageEntity): Long

    @Query("SELECT * FROM dispatch_message WHERE id = :id")
    suspend fun get(id: String): DispatchMessageEntity?

    @Query("SELECT * FROM dispatch_message ORDER BY createdUtcMs DESC, id DESC")
    fun observeAll(): Flow<List<DispatchMessageEntity>>

    @Query("SELECT * FROM dispatch_message ORDER BY createdUtcMs DESC, id DESC")
    suspend fun all(): List<DispatchMessageEntity>

    /** The inbox cursor: the newest message this phone holds. */
    @Query("SELECT id FROM dispatch_message ORDER BY createdUtcMs DESC, id DESC LIMIT 1")
    suspend fun newestId(): String?

    @Query("SELECT * FROM dispatch_message WHERE receiptDirty = 1 ORDER BY createdUtcMs")
    suspend fun dirty(): List<DispatchMessageEntity>

    @Query("UPDATE dispatch_message SET deliveredUtcMs = :at, receiptDirty = 1, rev = rev + 1 WHERE id = :id AND deliveredUtcMs IS NULL")
    suspend fun delivered(id: String, at: Long): Int

    @Query("UPDATE dispatch_message SET spokenUtcMs = :at, receiptDirty = 1, rev = rev + 1 WHERE id = :id AND spokenUtcMs IS NULL")
    suspend fun spoken(id: String, at: Long): Int

    /** An acknowledgment also marks the message delivered. Only the first counts. */
    @Query(
        "UPDATE dispatch_message SET ackedUtcMs = :at, ackVia = :via, deliveredUtcMs = coalesce(deliveredUtcMs, :at), " +
            "receiptDirty = 1, rev = rev + 1 WHERE id = :id AND ackedUtcMs IS NULL",
    )
    suspend fun acknowledged(id: String, at: Long, via: String): Int

    /** The one reply, after the acknowledgment. */
    @Query("UPDATE dispatch_message SET reply = :reply, receiptDirty = 1, rev = rev + 1 WHERE id = :id AND reply IS NULL AND ackedUtcMs IS NOT NULL")
    suspend fun replied(id: String, reply: String): Int

    /** Steps the server already has (from another phone of the same scouter) fill the ones this phone lacks. */
    @Query(
        "UPDATE dispatch_message SET deliveredUtcMs = coalesce(deliveredUtcMs, :delivered), spokenUtcMs = coalesce(spokenUtcMs, :spoken), " +
            "ackVia = CASE WHEN ackedUtcMs IS NULL THEN :via ELSE ackVia END, ackedUtcMs = coalesce(ackedUtcMs, :acked), " +
            "reply = coalesce(reply, :reply) WHERE id = :id",
    )
    suspend fun merge(id: String, delivered: Long?, spoken: Long?, acked: Long?, via: String?, reply: String?): Int

    /** The server took the receipt as of [rev]; a later change keeps the flag. */
    @Query("UPDATE dispatch_message SET receiptDirty = 0, attempts = 0, lastError = NULL WHERE id = :id AND rev = :rev")
    suspend fun sent(id: String, rev: Int): Int

    @Query("UPDATE dispatch_message SET attempts = attempts + 1, lastError = :error WHERE id = :id")
    suspend fun retryLater(id: String, error: String?): Int

    /** The server will never take it (not a recipient any more, a reply it refused): stop trying. */
    @Query("UPDATE dispatch_message SET receiptDirty = 0, lastError = :error WHERE id = :id")
    suspend fun giveUp(id: String, error: String): Int

    /**
     * Old messages with nothing left to send: acknowledged or expired before [beforeUtcMs], or never acknowledged and
     * sent before it (the inbox shows a week).
     */
    @Query(
        "DELETE FROM dispatch_message WHERE receiptDirty = 0 AND (ackedUtcMs < :beforeUtcMs OR expiresUtcMs < :beforeUtcMs " +
            "OR createdUtcMs < :beforeUtcMs)",
    )
    suspend fun prune(beforeUtcMs: Long): Int

    @Query("DELETE FROM dispatch_message")
    suspend fun clear()
}
