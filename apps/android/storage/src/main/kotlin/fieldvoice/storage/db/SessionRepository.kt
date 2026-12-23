package fieldvoice.storage.db

import androidx.room.withTransaction
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.SessionLifecycle
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.security.FieldCipher
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.PlaintextFieldCipher
import fieldvoice.core.security.SealedFieldException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext

/** Fields set together with a status change (null = leave as is). */
data class SessionPatch(
    val endFrame: Long? = null,
    val durationMs: Long? = null,
    val endReason: EndReason? = null,
    val closingReason: EndReason? = null,
    val manifestSha256: String? = null,
    val committedUtcMs: Long? = null,
    val reportId: String? = null,
    val lastError: String? = null,
    val purgeAfterUtcMs: Long? = null,
    /** T5.5: the receipt JWS, set together with [ackedUtcMs] only after the signature verified. */
    val receiptJws: String? = null,
    val ackedUtcMs: Long? = null,
)

private enum class ReportWrite { NEW, UPDATED, KEPT }

/** What [SessionRepository.storeResult] did. */
data class StoredResult(
    /** Reports seen for the first time. */
    val newReports: List<String>,
    /** Reports stored at a newer version. */
    val updatedReports: List<String>,
    /** The Session moved UPLOADED → RESULT_READY. */
    val resultReady: Boolean,
    /** No report: the Session went on to DONE. */
    val done: Boolean,
)

/** A chunk whose FLAC is written and hashed (`EncodedChunk` in core-audio, which storage can't see). */
data class RecordedChunk(
    val seq: Int,
    val epoch: Int,
    val startFrame: Long,
    val frames: Long,
    val flacPath: String,
    val bytes: Long,
    val sha256: String,
)

/**
 * Session rows and their lifecycle (08 §1.6, §3.1). Every status change is a compare-and-set
 * ([transition]); an illegal `from → to` (not in [SessionLifecycle]) is reported to [onIllegal] and
 * refused without touching the database. Leases ([acquireLease]) decide which of the two uploaders
 * (in-service and WorkManager, F4) works on a Session.
 *
 * [nowUtcMs] is the wall clock: leases and purge times are wall-clock times as in 08 §3.3.
 *
 * **Content columns** (red team, hardened mode): report payloads, the outbox's revision and conflict JSON,
 * the draft transcript, the transcript check (T7.6) and trail fixes are sealed with [fields] on the way in and opened on the way out,
 * so the SQLCipher key alone (which opens on a locked phone) doesn't reveal them. Every write works while
 * the device is locked. A read of a value written by an earlier process needs the device unlocked: the
 * suspend getters ([report], [revision], [revisionsFor], [pendingRevisions], [draft], [trailSlice]) then
 * throw [KeyLockedException]; the flows leave such rows out and look again every [lockedRetryMs] until
 * they open. A value that doesn't authenticate throws [SealedFieldException] from a getter and reads as
 * empty in a flow (its JSON then fails to decode, as a damaged row would). Baseline mode
 * ([PlaintextFieldCipher]) stores and returns everything as before.
 */
class SessionRepository(
    private val db: FieldVoiceDatabase,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    fields: FieldCipher = PlaintextFieldCipher,
    private val lockedRetryMs: Long = LOCKED_RETRY_MS,
    private val onIllegal: (String) -> Unit = {},
) {
    private val sessions = db.sessions()
    private val chunks = db.chunks()
    private val cols = SealedColumns(fields)

    /** The phone's measurements until they are exported (T5.18). */
    val metrics: MetricStore = MetricStore(db.metrics())

    /** The nearby-fault cache (T6.12). */
    fun faultCache(): FaultCacheDao = db.faults()
    fun crewAlertCache(): CrewAlertCacheDao = db.crewAlerts()
    fun workOrderCache(): WorkOrderCacheDao = db.workOrders()
    fun briefingCache(): BriefingCacheDao = db.briefing()
    fun messages(): DispatchMessageDao = db.messages()

    /** The photo queue (T6.10). */
    fun photos(): PhotoDao = db.photos()

    /** Upload-queue counts for "Report a problem" (T6.21): counts only, never which Session. */
    suspend fun queueCounts(): QueueCounts {
        val pending = sessions.pendingUpload()
        return QueueCounts(pending.n, chunks.notUploaded(), db.revisions().pendingCount() + db.submissions().pendingCount(), metrics.count(), pending.oldestUtcMs)
    }

    /** Inserts a RECORDING row. Returns false if the Session already exists (idempotent restart). */
    suspend fun createRecording(row: SessionEntity): Boolean {
        require(row.status == SessionStatus.RECORDING) { "a new Session starts RECORDING, not ${row.status}" }
        return sessions.insert(row) != -1L
    }

    suspend fun get(id: String): SessionEntity? = sessions.get(id)

    /**
     * Compare-and-set: moves [id] to [to] if its status is in [from], applying [patch] in the same
     * statement. With [leaseOwner], the caller must also hold an unexpired lease. Returns whether the
     * row changed. Never forces: a lost race just returns false.
     */
    suspend fun transition(
        id: String,
        from: Set<SessionStatus>,
        to: SessionStatus,
        patch: SessionPatch = SessionPatch(),
        leaseOwner: String? = null,
    ): Boolean {
        val illegal = from.filterNot { SessionLifecycle.isLegal(it, to) }
        if (from.isEmpty() || illegal.isNotEmpty()) {
            onIllegal("illegal session transition $illegal -> $to for $id")
            return false
        }
        val now = nowUtcMs()
        return sessions.cas(
            id = id, from = from.toList(), to = to, now = now, trashPurgeAt = now + TRASH_RETENTION_MS,
            leaseOwner = leaseOwner, endFrame = patch.endFrame, durationMs = patch.durationMs,
            endReason = patch.endReason, closingReason = patch.closingReason, manifestSha256 = patch.manifestSha256,
            committedUtcMs = patch.committedUtcMs, reportId = patch.reportId, lastError = patch.lastError,
            purgeAfterUtcMs = patch.purgeAfterUtcMs, receiptJws = patch.receiptJws, ackedUtcMs = patch.ackedUtcMs,
        ) == 1
    }

    /** CLOSING → SEALED with the manifest digest. Idempotent: true if it is already sealed with that digest. */
    suspend fun seal(id: String, manifestSha256: String, patch: SessionPatch = SessionPatch()): Boolean {
        if (transition(id, setOf(SessionStatus.CLOSING), SessionStatus.SEALED, patch.copy(manifestSha256 = manifestSha256))) return true
        val row = sessions.get(id) ?: return false
        return row.manifestSha256 == manifestSha256 && row.status != SessionStatus.RECORDING && row.status != SessionStatus.CLOSING
    }

    /** T5.18: when the Session was first sealed, and the manifest's end of speech (null: unknown). */
    suspend fun setTiming(id: String, sealedUtcMs: Long = nowUtcMs(), speechEndUtcMs: Long?) {
        sessions.setTiming(id, sealedUtcMs, speechEndUtcMs)
    }

    /** Records an encoded chunk and refreshes the Session's totals, atomically. Idempotent per (id, seq). */
    suspend fun recordChunk(id: String, c: RecordedChunk) = db.withTransaction {
        val existing = chunks.get(id, c.seq)
        if (existing?.status == ChunkStatus.UPLOADED) {
            check(existing.sha256 == c.sha256) { "chunk $id/${c.seq} already uploaded with another digest" }
        } else {
            chunks.upsert(
                AudioChunkEntity(
                    sessionId = id, seq = c.seq, epoch = c.epoch, startFrame = c.startFrame, frames = c.frames,
                    status = ChunkStatus.ENCODED, flacPath = c.flacPath, bytes = c.bytes, sha256 = c.sha256,
                    attempts = existing?.attempts ?: 0,
                ),
            )
        }
        sessions.refreshChunkTotals(id)
    }

    /**
     * Takes the upload lease for [ttlMs] (08 §3.5: 2 min, renewed per chunk). True if [owner] now holds
     * it. Re-entrant for the same owner; only uploadable statuses (RECORDING, SEALED, UPLOADING) can be leased.
     */
    suspend fun acquireLease(id: String, owner: String, ttlMs: Long = LEASE_TTL_MS): Boolean {
        val now = nowUtcMs()
        return sessions.acquireLease(id, owner, now, now + ttlMs) == 1
    }

    /** Extends a lease [owner] still holds; false if it lapsed (stop working on the Session). */
    suspend fun renewLease(id: String, owner: String, ttlMs: Long = LEASE_TTL_MS): Boolean {
        val now = nowUtcMs()
        return sessions.renewLease(id, owner, now, now + ttlMs) == 1
    }

    suspend fun releaseLease(id: String, owner: String): Boolean = sessions.releaseLease(id, owner) == 1

    /** Sessions with a free or expired lease, urgent first, then oldest first. */
    suspend fun uploadable(): List<SessionEntity> = sessions.uploadable(nowUtcMs())

    suspend fun openSessions(): List<SessionEntity> = sessions.openSessions()

    fun observeQueue(): Flow<List<SessionEntity>> = sessions.observeQueue()

    // ---- shifts (the session row's foreign key) -------------------------------------------------

    /** Inserts the shift row if it doesn't exist yet. Returns true if inserted. */
    suspend fun openShift(s: ShiftEntity): Boolean = db.withTransaction {
        if (db.shifts().get(s.id) != null) false else { db.shifts().upsert(s); true }
    }

    suspend fun endShift(id: String, status: ShiftStatus = ShiftStatus.ENDED, reason: String? = null): Boolean =
        db.shifts().end(id, status, nowUtcMs(), reason) == 1

    suspend fun shift(id: String): ShiftEntity? = db.shifts().get(id)

    /** The capture service is alive (08 §2.5 E7): written every 60 s during a shift. */
    suspend fun heartbeat(id: String, utcMs: Long, monoNs: Long): Boolean = db.shifts().heartbeat(id, utcMs, monoNs) == 1

    suspend fun activeShifts(): List<ShiftEntity> = db.shifts().active()

    suspend fun shiftsEndedBefore(cutoffUtcMs: Long): List<ShiftEntity> = db.shifts().endedBefore(cutoffUtcMs)

    // ---- retention (T2.9, 08 §3.5 RetentionWorker) ------------------------------------------------

    /** TRASHED Sessions whose 24 h undo window is over. */
    suspend fun purgeDue(): List<SessionEntity> = sessions.purgeDue(nowUtcMs())

    /** Acked Sessions (verified receipt) whose local copy is due: DONE, or acked before [cutoffUtcMs] (T5.5). */
    suspend fun ackedDue(cutoffUtcMs: Long): List<SessionEntity> = sessions.ackedDue(cutoffUtcMs)

    suspend fun markShredded(id: String): Boolean = sessions.markShredded(id, nowUtcMs()) == 1

    suspend fun deleteDraft(id: String): Int = db.drafts().delete(id)

    /** The on-device draft transcript (T5.16), one per Session; a re-run replaces it. Sealed in hardened mode. */
    suspend fun saveDraft(d: DraftTranscriptEntity) = db.drafts().upsert(sealed(d, cols.sealing()))

    /** Throws [KeyLockedException] for a hardened draft an earlier process wrote while the device is locked. */
    suspend fun draft(id: String): DraftTranscriptEntity? = db.drafts().get(id)?.let { opened(it) }

    /** Whether a Session has a draft, without opening it, so it works on a locked device too. */
    suspend fun hasDraft(id: String): Boolean = db.drafts().get(id) != null

    /**
     * Moves the WAL into the main file and truncates it (10 §4.10 step 4), so deleted rows don't linger
     * in the log. Returns false if a reader kept part of the WAL busy (the next run tries again).
     */
    suspend fun checkpoint(): Boolean = withContext(Dispatchers.IO) {
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { c -> c.moveToFirst() && c.getInt(0) == 0 }
    }

    /** Deletes PURGED tombstones older than [cutoffUtcMs] with their file rows (chunk rows cascade). */
    suspend fun deleteTombstones(cutoffUtcMs: Long): Int = db.withTransaction {
        val ids = sessions.tombstonesBefore(cutoffUtcMs)
        if (ids.isNotEmpty()) db.files().deleteFor(ids)
        sessions.deleteTombstones(cutoffUtcMs)
    }

    /** Trail rows older than [cutoffUtcMs] (08 §3.5: shift end + 12 h). */
    suspend fun deleteTrailBefore(cutoffUtcMs: Long) = db.trail().deleteOlderThan(cutoffUtcMs)

    /** Stores a trail fix; in hardened mode its position and motion are sealed. Returns the row id. */
    suspend fun addTrailPoint(p: TrailPointEntity): Long = db.trail().insert(sealed(p, cols.sealing()))

    /** The fixes of boot [boot] between two monotonic times, opened. [KeyLockedException] as [report]. */
    suspend fun trailSlice(boot: Int, fromMonoNs: Long, toMonoNs: Long): List<TrailPointEntity> =
        db.trail().slice(boot, fromMonoNs, toMonoNs).map { opened(it) }

    // ---- upload bookkeeping (T2.6) ----------------------------------------------------------------

    suspend fun chunks(id: String): List<AudioChunkEntity> = chunks.all(id)

    /** ENCODED → UPLOADED once the server holds the chunk (201 or 200 duplicate). */
    suspend fun markChunkUploaded(id: String, seq: Int): Boolean = chunks.markUploaded(id, seq, nowUtcMs()) == 1

    /** `PUT /sessions/{sid}` was accepted: chunks may follow. */
    suspend fun markServerAcked(id: String, urgentSent: Boolean = false): Boolean = sessions.markServerAcked(id, urgentSent) == 1

    /** The urgent hint came after the start: the next upload run re-opens the Session with it (T3.6). */
    suspend fun markUrgent(id: String): Boolean = sessions.markUrgent(id) == 1

    /** A failed upload attempt: count it and keep the error and the next attempt time for support and UI. */
    suspend fun recordAttempt(id: String, error: String?, nextAttemptUtcMs: Long? = null): Boolean =
        sessions.recordAttempt(id, error?.take(500), nextAttemptUtcMs) == 1

    suspend fun file(id: String, name: String): SessionFileEntity? = db.files().get(id, name)

    /** Records that [name] (an events part or the trail batch) is stored on the server with [sha256]. */
    suspend fun markFileUploaded(id: String, name: String, sha256: String, bytes: Long) {
        val now = nowUtcMs()
        db.files().upsert(SessionFileEntity(id, name, sha256, bytes, FileStatus.UPLOADED, now))
    }

    /** The sealed manifest was rewritten (adopted after enrolment): keep the row's digest in step. */
    suspend fun setManifestSha256(id: String, sha256: String): Boolean = sessions.setManifestSha256(id, sha256) == 1

    /** Sessions in [statuses], leased or not, urgent first (shift-end hand-off, sweep). */
    suspend fun inStatus(statuses: Set<SessionStatus>): List<SessionEntity> = sessions.inStatus(statuses.toList())

    /** Stores a fetched report unless the same or a newer version is already stored (08 §3.3 ReportDao note). */
    suspend fun storeReport(r: ReportEntity): Boolean = db.withTransaction { storeReportLocked(r) != ReportWrite.KEPT }

    /**
     * A fetched report is not stored over one whose revisions aren't settled with the server yet: the
     * phone's outcome stands, and the outbox stores the server's copy as it sends them (T4.5).
     */
    private suspend fun storeReportLocked(r: ReportEntity): ReportWrite {
        val stored = db.reports().get(r.reportId)
        if (stored != null && stored.version >= r.version) return ReportWrite.KEPT
        if (stored != null && db.revisions().unsent(r.reportId) > 0) return ReportWrite.KEPT
        upsertReport(
            if (stored != null) {
                r.copy(
                    reviewState = stored.reviewState, reviewAttempts = stored.reviewAttempts,
                    reviewDeadlineUtcMs = stored.reviewDeadlineUtcMs,
                )
            } else {
                r
            },
        )
        return if (stored == null) ReportWrite.NEW else ReportWrite.UPDATED
    }

    /** Throws [KeyLockedException] for a hardened report an earlier process stored while the device is locked. */
    suspend fun report(reportId: String): ReportEntity? = db.reports().get(reportId)?.let { opened(it) }

    /** A report's urgency, which is never sealed, so it reads on a locked device too. Null for no report. */
    suspend fun reportUrgent(reportId: String): Boolean? = db.reports().get(reportId)?.urgent

    // ---- transcript check (Rscribe T7.6) ------------------------------------------------------------

    /**
     * The server's transcript of [sid], waiting for the scouter's check: a new row (returns true), or a
     * fresher copy of one still AWAITING (returns false; a check already made is kept as it is).
     */
    suspend fun storeCheck(sid: String, transcriptJson: String, dueUtcMs: Long?): Boolean = db.withTransaction {
        val now = nowUtcMs()
        val json = if (cols.sealing()) cols.seal(transcriptJson, SealedColumns.checkAad(sid, "transcriptJson")) else transcriptJson
        if (db.submissions().insert(SubmissionOutboxEntity(sid, json, dueUtcMs, now)) != -1L) {
            true
        } else {
            db.submissions().refresh(sid, json, dueUtcMs, now)
            false
        }
    }

    suspend fun check(sid: String): SubmissionOutboxEntity? = db.submissions().get(sid)?.let { opened(it) }

    fun observeCheck(sid: String): Flow<SubmissionOutboxEntity?> = db.submissions().observe(sid).opening { c -> c?.let { open(it) } }

    /** Every check on the phone, oldest first (the queue's "check transcript" rows). */
    fun observeChecks(): Flow<List<SubmissionOutboxEntity>> = db.submissions().observeAll().opening { rows -> rows.mapNotNull { open(it) } }

    /**
     * The scouter's check of [sid]: AWAITING → PENDING with its words ([editsJson], a `WordEdit` array),
     * the photos kept and the Idempotency-Key [key]. False when it no longer waits (already submitted,
     * or the server stopped waiting).
     */
    suspend fun submitCheck(sid: String, verifiedText: String, editsJson: String, photoIdsJson: String, key: String): Boolean {
        val on = cols.sealing()
        val text = if (on) cols.seal(verifiedText, SealedColumns.checkAad(sid, "verifiedText")) else verifiedText
        val edits = if (on) cols.seal(editsJson, SealedColumns.checkAad(sid, "editsJson")) else editsJson
        return db.submissions().submit(sid, text, edits, photoIdsJson, key, nowUtcMs()) == 1
    }

    /** Checks to send, oldest first. Throws [KeyLockedException] when a sealed one needs an unlock. */
    suspend fun pendingChecks(): List<SubmissionOutboxEntity> = db.submissions().pending().map { opened(it) }

    suspend fun checkSending(sid: String): Boolean = db.submissions().markSending(sid) == 1

    suspend fun checkRetryLater(sid: String, error: String?): Boolean = db.submissions().retryLater(sid, error?.take(500)) == 1

    /** A sent check's outcome ([CheckState.ACKED], [CheckState.EXPIRED] or [CheckState.FAILED]). */
    suspend fun checkSettled(sid: String, state: CheckState, error: String? = null): Boolean {
        require(state == CheckState.ACKED || state == CheckState.EXPIRED || state == CheckState.FAILED) { "not an outcome: $state" }
        return db.submissions().settle(sid, state, error?.take(500)) == 1
    }

    /** The server stopped waiting for a check the scouter hadn't made. */
    suspend fun checkExpired(sid: String, reason: String): Boolean = db.submissions().expire(sid, reason.take(500)) == 1

    /** Checks the voice path may read out (T7.6 driving safety). */
    fun observeCheckVoiceQueue(): Flow<List<SubmissionOutboxEntity>> =
        db.submissions().observeVoiceQueue().opening { rows -> rows.mapNotNull { open(it) } }

    /** A check is being read out: ANNOUNCED, one more attempt. */
    suspend fun checkVoiced(sid: String): Boolean = db.submissions().voiced(sid, VoiceReviewState.ANNOUNCED) == 1

    /** Left for later: voiced again ([voiceAgain]) or left for the screen. */
    suspend fun checkVoiceDeferred(sid: String, voiceAgain: Boolean): Boolean =
        db.submissions().setVoiceState(sid, if (voiceAgain) VoiceReviewState.QUEUED_VOICE else VoiceReviewState.DEFERRED) == 1

    suspend fun deleteCheck(sid: String): Int = db.submissions().delete(sid)

    // ---- voice review (T4.4) -------------------------------------------------------------------------

    /** Reports the voice review may read out, oldest first (the coordinator orders them). */
    fun observeVoiceQueue(): Flow<List<ReportEntity>> = db.reports().observeVoiceQueue().opening { rows -> rows.mapNotNull { open(it) } }

    /** A report is being voiced: ANNOUNCED, one more attempt. */
    suspend fun voiceAnnounced(reportId: String): Boolean = db.reports().setReview(reportId, VoiceReviewState.ANNOUNCED) == 1

    /** Left for later: QUEUED_VOICE (voiced again), or DEFERRED (the screen). Not a new attempt. */
    suspend fun voiceDeferred(reportId: String, voiceAgain: Boolean): Boolean =
        db.reports().setReviewState(reportId, if (voiceAgain) VoiceReviewState.QUEUED_VOICE else VoiceReviewState.DEFERRED) == 1

    /** A Q&A answer was read out: the voice review is done with it. */
    suspend fun voiceDone(reportId: String): Boolean = db.reports().setReviewState(reportId, VoiceReviewState.DONE) == 1

    /**
     * The review's outcome (08 §6.5): the revision into the outbox (its id is the `Idempotency-Key`, so
     * a second insert of the same one is ignored) and the report's local [status], in one transaction.
     * T4.5's `RevisionOutboxWorker` sends it.
     */
    suspend fun submitRevision(r: RevisionOutboxEntity, status: ReportStatus): Boolean = db.withTransaction {
        val added = db.revisions().enqueue(sealed(r, cols.sealing())) != -1L
        if (added) db.reports().resolve(r.reportId, status, VoiceReviewState.DONE)
        added
    }

    suspend fun pendingRevisions(): List<RevisionOutboxEntity> = db.revisions().pending().map { opened(it) }

    /**
     * A screen edit (T4.6) into the outbox. Unlike [submitRevision] it decides nothing: the report's
     * status and review state stay. False if the same revision is already there.
     */
    suspend fun submitEdit(r: RevisionOutboxEntity): Boolean = db.revisions().enqueue(sealed(r, cols.sealing())) != -1L

    /** The queue screen (T4.6, 04 §2.4): Sessions newest first, every report and every outbox row. */
    fun observeQueueWithReports(): Flow<QueueRows> =
        combine(sessions.observeQueue(), db.reports().observeAll(), db.revisions().observeAll(), db.drafts().observeTexts()) { s, r, v, d ->
            QueueRows(s, r, v, d)
        }.opening { q ->
            QueueRows(
                q.sessions, q.reports.mapNotNull { open(it) }, q.revisions.mapNotNull { open(it) },
                q.drafts.mapNotNull { d -> open(d) { DraftText(d.sessionId, cols.open(d.text, SealedColumns.draftAad(d.sessionId, "text"))) } },
            )
        }

    /** A Session's on-device draft as it appears (T5.17): the review screen previews it until the server's transcript is there. */
    fun observeDraft(id: String): Flow<DraftTranscriptEntity?> = db.drafts().observe(id).opening { d -> d?.let { open(it) } }

    /** A report with its outbox rows, for the review screen (T4.6): both change as edits are made and sent. */
    fun observeReportWithRevisions(reportId: String): Flow<Pair<ReportEntity?, List<RevisionOutboxEntity>>> =
        db.reports().observe(reportId).combine(db.revisions().observeForReport(reportId)) { r, rows -> r to rows }
            .opening { (r, rows) -> r?.let { open(it) } to rows.mapNotNull { open(it) } }

    // ---- revision outbox (T4.5, 08 §6.5) -----------------------------------------------------------

    /** Throws [KeyLockedException] for a hardened row an earlier process wrote while the device is locked. */
    suspend fun revision(id: String): RevisionOutboxEntity? = db.revisions().get(id)?.let { opened(it) }

    /** A report's revisions, oldest first, in every status. [KeyLockedException] as [revision]. */
    suspend fun revisionsFor(reportId: String): List<RevisionOutboxEntity> = db.revisions().forReport(reportId).map { opened(it) }

    /** About to send: SENDING, one more attempt. A SENDING row after a crash is sent again under the same key. */
    suspend fun revisionSending(id: String): Boolean = db.revisions().markSending(id) == 1

    /** Not sent for now (network, 5xx, sign-in): PENDING again with the reason. */
    suspend fun revisionRetryLater(id: String, error: String?): Boolean = db.revisions().retryLater(id, error?.take(500)) == 1

    /**
     * The server refused it for good (a bug or a report that is gone): FAILED, never sent again. With [serverCopy] (a refused decision) the report takes the
     * server's outcome back once nothing else of it is unsent, so the phone stops showing a decision the
     * server refused.
     */
    suspend fun revisionFailed(id: String, error: String, serverCopy: ReportEntity? = null): Boolean = db.withTransaction {
        val settled = db.revisions().settle(id, OutboxStatus.FAILED, error.take(500), null, null) == 1
        if (settled && serverCopy != null && db.revisions().unsent(serverCopy.reportId) == 0) storeServerCopy(serverCopy, keepOutcome = false)
        settled
    }

    /**
     * The server applied revision [id] (or already had it): ACKED at [version]. [report] is the server's
     * copy after it, stored over the phone's unless the phone holds a newer one; while other revisions of
     * the report are unsent the phone's outcome (status) stays. With none left and the report no longer
     * waiting for review, its Session is DONE.
     */
    suspend fun revisionAcked(id: String, version: Int, report: ReportEntity?): Boolean = db.withTransaction {
        val row = db.revisions().get(id) ?: return@withTransaction false
        db.revisions().settle(id, OutboxStatus.ACKED, null, version, null)
        val unsent = db.revisions().unsent(row.reportId)
        if (report != null) storeServerCopy(report, keepOutcome = unsent > 0)
        val stored = db.reports().get(row.reportId)
        if (unsent == 0 && stored != null && stored.status != ReportStatus.NEEDS_REVIEW) {
            transition(stored.sessionId, setOf(SessionStatus.RESULT_READY, SessionStatus.REVIEWING), SessionStatus.DONE)
        }
        true
    }

    /**
     * A 412 the outbox can rebase (08 §6.5): the server's [current] copy is stored keeping the phone's
     * outcome, and the report's unsent revisions made against [from] now go against `current.version`.
     */
    suspend fun revisionRebased(reportId: String, from: Int, current: ReportEntity): Int = db.withTransaction {
        require(current.reportId == reportId) { "report ${current.reportId} for $reportId" }
        storeServerCopy(current, keepOutcome = true)
        db.revisions().rebase(reportId, from, current.version)
    }

    /**
     * A 412 the outbox can't rebase: the server changed what revision [id] is about. It waits as
     * CONFLICT with the server's report ([theirsJson]) until the user picks ([keepMine] or [takeTheirs]);
     * the report's later revisions wait behind it. The report goes back to review, on the screen.
     */
    suspend fun revisionConflict(id: String, theirsJson: String): Boolean = db.withTransaction {
        val row = db.revisions().get(id) ?: return@withTransaction false
        val theirs = if (cols.sealing()) cols.seal(theirsJson, SealedColumns.revisionAad(id, "conflictJson")) else theirsJson
        db.revisions().settle(id, OutboxStatus.CONFLICT, "the report changed on the server", null, theirs)
        db.reports().resolve(row.reportId, ReportStatus.NEEDS_REVIEW, VoiceReviewState.DEFERRED)
        true
    }

    fun observeRevisionConflicts(): Flow<List<RevisionOutboxEntity>> =
        db.revisions().observeConflicts().opening { rows -> rows.mapNotNull { open(it) } }

    /**
     * The user keeps their revision [id] over the server's [theirs]: it is sent again on top of it, with
     * the report's other unsent revisions, and the phone shows [mine] (its outcome) meanwhile. An edit
     * has no outcome ([mine] null): the phone's status and review state stay.
     */
    suspend fun keepMine(id: String, theirs: ReportEntity, mine: ReportStatus?): Boolean = db.withTransaction {
        val row = db.revisions().get(id)?.takeIf { it.status == OutboxStatus.CONFLICT } ?: return@withTransaction false
        db.revisions().settle(id, OutboxStatus.PENDING, null, null, null)
        db.revisions().rebase(row.reportId, row.baseVersion, theirs.version)
        storeServerCopy(theirs, keepOutcome = mine == null)
        if (mine != null) db.reports().resolve(row.reportId, mine, VoiceReviewState.DONE)
        true
    }

    /**
     * The user takes the server's [theirs]: revision [id] and the report's other unsent revisions are
     * dropped (FAILED), and the server's copy is stored as it is. A report that still waits for review
     * stays on the screen (DEFERRED), never read out again.
     */
    suspend fun takeTheirs(id: String, theirs: ReportEntity): Boolean = db.withTransaction {
        val row = db.revisions().get(id)?.takeIf { it.status == OutboxStatus.CONFLICT } ?: return@withTransaction false
        db.revisions().forReport(row.reportId)
            .filter { it.status in setOf(OutboxStatus.PENDING, OutboxStatus.SENDING, OutboxStatus.CONFLICT) }
            .forEach { db.revisions().settle(it.id, OutboxStatus.FAILED, DROPPED_FOR_SERVER, null, null) }
        storeServerCopy(theirs, keepOutcome = false)
        val review = if (theirs.status == ReportStatus.NEEDS_REVIEW) VoiceReviewState.DEFERRED else VoiceReviewState.DONE
        db.reports().resolve(row.reportId, theirs.status, review)
        if (theirs.status != ReportStatus.NEEDS_REVIEW) {
            transition(theirs.sessionId, setOf(SessionStatus.RESULT_READY, SessionStatus.REVIEWING), SessionStatus.DONE)
        }
        true
    }

    /** The server's copy of a report, unless the phone has a newer one; [keepOutcome] keeps the phone's status. */
    private suspend fun storeServerCopy(r: ReportEntity, keepOutcome: Boolean) {
        val stored = db.reports().get(r.reportId)
        if (stored != null && stored.version > r.version) return
        upsertReport(
            if (stored == null) {
                r
            } else {
                r.copy(
                    status = if (keepOutcome) stored.status else r.status, sessionId = stored.sessionId,
                    reviewState = stored.reviewState, reviewAttempts = stored.reviewAttempts,
                    reviewDeadlineUtcMs = stored.reviewDeadlineUtcMs, fetchedUtcMs = stored.fetchedUtcMs,
                )
            },
        )
    }

    /**
     * A processed result arrived for Session [id] (T4.2, 08 §3.5 `FetchResultWorker`), stored atomically:
     * each report unless a newer version is already here; `urgentServer` if the server judged it urgent;
     * then UPLOADED → RESULT_READY with the report id. A result with no report (an empty Session, a
     * command) goes on to DONE. A Session already past UPLOADED (a refetch after a push) keeps its status.
     * The phone keeps one report per Session (`report.sessionId` is unique); the server sends one.
     */
    suspend fun storeResult(id: String, reports: List<ReportEntity>, urgentServer: Boolean): StoredResult = db.withTransaction {
        require(reports.all { it.sessionId == id }) { "reports of another Session" }
        require(reports.size <= 1) { "one report per Session, got ${reports.size}" }
        val writes = reports.map { it to storeReportLocked(it) }
        if (urgentServer) sessions.markUrgentServer(id)
        val first = reports.firstOrNull()
        val ready = transition(id, setOf(SessionStatus.UPLOADED), SessionStatus.RESULT_READY, SessionPatch(reportId = first?.reportId))
        val done = first == null && ready && transition(id, setOf(SessionStatus.RESULT_READY), SessionStatus.DONE)
        StoredResult(
            newReports = writes.filter { it.second == ReportWrite.NEW }.map { it.first.reportId },
            updatedReports = writes.filter { it.second == ReportWrite.UPDATED }.map { it.first.reportId },
            resultReady = ready,
            done = done,
        )
    }

    /** Sessions a result fetch can still change (T4.2): waiting for one, or with a report not yet done. */
    suspend fun fetchable(): List<SessionEntity> = sessions.inStatus(FETCHABLE.toList())

    // ---- push token (T4.2, 08 §6.6) ------------------------------------------------------------------

    suspend fun pushToken(): PushTokenEntity? = db.pushTokens().get()

    /** FCM issued [token]: store it unacknowledged unless it is the one the server already has. True if it changed. */
    suspend fun savePushToken(token: String): Boolean = db.withTransaction {
        val stored = db.pushTokens().get()
        if (stored?.token == token) {
            false
        } else {
            db.pushTokens().upsert(PushTokenEntity(token = token, registeredUtcMs = null, serverAck = false))
            true
        }
    }

    suspend fun markPushTokenAcked(token: String): Boolean = db.pushTokens().markAcked(token, nowUtcMs()) == 1

    // ---- content columns (red team, hardened mode) ---------------------------------------------------

    /**
     * Seals every content value still stored in the clear: rows written before hardened mode was on (an
     * install enrolled after it had reports, or an older version of the app). Needs no unlock. A no-op in
     * baseline mode. Then truncates the WAL, so the plaintext doesn't stay in the log; `secure_delete`
     * zeroes the pages the old values leave. Returns how many rows it sealed.
     */
    suspend fun sealPlaintext(): Int {
        if (!cols.sealing()) return 0
        val n = db.withTransaction {
            var n = 0
            for (r in db.reports().all()) {
                if (!SealedColumns.isSealed(r.payloadJson)) n += db.reports().setPayload(r.reportId, cols.seal(r.payloadJson, SealedColumns.reportAad(r.reportId)))
            }
            for (v in db.revisions().all()) {
                if (!SealedColumns.isSealed(v.payloadJson) || (v.conflictJson != null && !SealedColumns.isSealed(v.conflictJson))) {
                    val s = sealed(v, true)
                    n += db.revisions().setJson(v.id, s.payloadJson, s.conflictJson)
                }
            }
            for (d in db.drafts().all()) {
                if (!SealedColumns.isSealed(d.text) || !SealedColumns.isSealed(d.wordsJson)) {
                    db.drafts().upsert(sealed(d, true))
                    n++
                }
            }
            for (c in db.submissions().all()) {
                if (listOfNotNull(c.transcriptJson, c.verifiedText, c.editsJson).any { !SealedColumns.isSealed(it) }) {
                    val v = sealed(c)
                    n += db.submissions().setContent(c.sessionId, v.transcriptJson, v.verifiedText, v.editsJson)
                }
            }
            for (p in db.trail().unsealed()) n += db.trail().update(sealed(p, true))
            n
        }
        if (n > 0) checkpoint()
        return n
    }

    private suspend fun upsertReport(r: ReportEntity) = db.reports().upsert(sealed(r, cols.sealing()))

    private fun sealed(r: ReportEntity, on: Boolean) =
        if (on) r.copy(payloadJson = cols.seal(r.payloadJson, SealedColumns.reportAad(r.reportId))) else r

    private fun sealed(v: RevisionOutboxEntity, on: Boolean) = if (on) {
        v.copy(
            payloadJson = cols.seal(v.payloadJson, SealedColumns.revisionAad(v.id, "payloadJson")),
            conflictJson = v.conflictJson?.let { cols.seal(it, SealedColumns.revisionAad(v.id, "conflictJson")) },
        )
    } else {
        v
    }

    private fun sealed(d: DraftTranscriptEntity, on: Boolean) = if (on) {
        d.copy(
            text = cols.seal(d.text, SealedColumns.draftAad(d.sessionId, "text")),
            wordsJson = cols.seal(d.wordsJson, SealedColumns.draftAad(d.sessionId, "wordsJson")),
        )
    } else {
        d
    }

    private fun sealed(p: TrailPointEntity, on: Boolean) =
        if (on && p.sealed == null) TrailFix.blanked(p, cols.sealBytes(TrailFix.encode(p), SealedColumns.trailAad(p))) else p

    private fun opened(r: ReportEntity) = r.copy(payloadJson = cols.open(r.payloadJson, SealedColumns.reportAad(r.reportId)))

    private fun opened(v: RevisionOutboxEntity) = v.copy(
        payloadJson = cols.open(v.payloadJson, SealedColumns.revisionAad(v.id, "payloadJson")),
        conflictJson = v.conflictJson?.let { cols.open(it, SealedColumns.revisionAad(v.id, "conflictJson")) },
    )

    private fun opened(d: DraftTranscriptEntity) = d.copy(
        text = cols.open(d.text, SealedColumns.draftAad(d.sessionId, "text")),
        wordsJson = cols.open(d.wordsJson, SealedColumns.draftAad(d.sessionId, "wordsJson")),
    )

    private fun sealed(c: SubmissionOutboxEntity) = c.copy(
        transcriptJson = cols.seal(c.transcriptJson, SealedColumns.checkAad(c.sessionId, "transcriptJson")),
        verifiedText = c.verifiedText?.let { cols.seal(it, SealedColumns.checkAad(c.sessionId, "verifiedText")) },
        editsJson = c.editsJson?.let { cols.seal(it, SealedColumns.checkAad(c.sessionId, "editsJson")) },
    )

    private fun opened(c: SubmissionOutboxEntity) = c.copy(
        transcriptJson = cols.open(c.transcriptJson, SealedColumns.checkAad(c.sessionId, "transcriptJson")),
        verifiedText = c.verifiedText?.let { cols.open(it, SealedColumns.checkAad(c.sessionId, "verifiedText")) },
        editsJson = c.editsJson?.let { cols.open(it, SealedColumns.checkAad(c.sessionId, "editsJson")) },
    )

    private fun opened(p: TrailPointEntity) = p.sealed?.let { TrailFix.decode(p, cols.openBytes(it, SealedColumns.trailAad(p))) } ?: p

    /** One pass over a flow's rows: whether a row was left out because the device is locked. */
    private inner class Opening {
        var locked = false

        /** [row] opened; null (and [locked]) when it needs an unlock; its content blank when it doesn't authenticate. */
        fun <T> open(row: T, block: (T) -> T): T? = try {
            block(row)
        } catch (_: KeyLockedException) {
            locked = true
            null
        } catch (_: SealedFieldException) {
            blank(row)
        }

        fun open(r: ReportEntity): ReportEntity? = open(r) { opened(it) }

        fun open(v: RevisionOutboxEntity): RevisionOutboxEntity? = open(v) { opened(it) }

        fun open(d: DraftTranscriptEntity): DraftTranscriptEntity? = open(d) { opened(it) }

        fun open(c: SubmissionOutboxEntity): SubmissionOutboxEntity? = open(c) { opened(it) }

        @Suppress("UNCHECKED_CAST")
        private fun <T> blank(row: T): T = when (row) {
            is ReportEntity -> row.copy(payloadJson = "") as T
            is RevisionOutboxEntity -> row.copy(payloadJson = "", conflictJson = row.conflictJson?.let { "" }) as T
            is DraftTranscriptEntity -> row.copy(text = "", wordsJson = "") as T
            is DraftText -> row.copy(text = "") as T
            is SubmissionOutboxEntity -> row.copy(transcriptJson = "", verifiedText = row.verifiedText?.let { "" }, editsJson = row.editsJson?.let { "" }) as T
            else -> throw IllegalArgumentException("no content columns in ${row!!::class.simpleName}")
        }
    }

    /**
     * Opens each value of a Room flow off the main thread (K_read is a Keystore call). While a row is
     * left out for a locked device, the same value is opened again every [lockedRetryMs], so it shows up
     * once the device is unlocked without waiting for the table to change.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T, R> Flow<T>.opening(open: Opening.(T) -> R): Flow<R> = transformLatest { value ->
        var first = true
        var last: R? = null
        while (true) {
            val pass = Opening()
            val out = pass.open(value)
            if (first || out != last) emit(out)
            first = false
            last = out
            if (!pass.locked) break
            delay(lockedRetryMs)
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        /** Statuses whose result a fetch can still change: before it, and while its report is reviewed. */
        val FETCHABLE: Set<SessionStatus> = setOf(SessionStatus.UPLOADED, SessionStatus.RESULT_READY, SessionStatus.REVIEWING)
        const val LEASE_TTL_MS: Long = 2 * 60_000L

        /** How often a flow tries again to open rows left out while the device was locked. */
        const val LOCKED_RETRY_MS: Long = 15_000L
        const val TRASH_RETENTION_MS: Long = 24 * 60 * 60_000L

        /** `lastError` of a revision the user dropped for the server's version. */
        const val DROPPED_FOR_SERVER = "dropped: the user kept the server's version"
    }
}

/** [SessionRepository.observeQueueWithReports]'s rows. */
data class QueueRows(
    val sessions: List<SessionEntity>,
    val reports: List<ReportEntity>,
    val revisions: List<RevisionOutboxEntity>,
    val drafts: List<DraftText> = emptyList(),
)

/** See [SessionRepository.queueCounts]. */
data class QueueCounts(
    val sessions: Int,
    val chunks: Int,
    /** Revisions and transcript checks (T7.6) waiting to be sent. */
    val revisions: Int,
    val metrics: Int,
    val oldestPendingUtcMs: Long?,
)
