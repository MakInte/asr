package fieldvoice.storage

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionRepository

/** Local retention (08 §3.5 `RetentionWorker`, 10 §4.10, 12 R-privacy defaults). */
data class RetentionConfig(
    /**
     * `privacy.localRetentionAfterAckHours` (10 §4.10; the value is a G5.0 legal item): an acked Session's
     * audio is kept until its report is settled (DONE) or this long after the verified receipt, whichever
     * comes first. Capped at [MAX_AFTER_ACK_MS] (10 §5.2: local retention ≤ 7 days, compiled in).
     */
    val afterAckMs: Long = 24 * HOUR_MS,
    /** `privacy.localTrailRetentionHours`: location kept after a shift ends ("on shift only" on the phone too). */
    val localTrailRetentionMs: Long = 12 * HOUR_MS,
    /** PURGED rows stay as tombstones this long (08 §3.1). */
    val tombstoneMs: Long = 30 * DAY_MS,
) {
    init {
        require(afterAckMs in 0..MAX_AFTER_ACK_MS) { "local retention after ack is capped at 7 days" }
    }

    companion object {
        const val HOUR_MS = 60 * 60_000L
        const val DAY_MS = 24 * HOUR_MS
        const val MAX_AFTER_ACK_MS = 7 * DAY_MS
    }
}

/** What one [Retention.run] removed. */
data class RetentionReport(
    val trashPurged: List<String> = emptyList(),
    /** Acked Sessions whose data key and package were deleted this run (DONE ones are also PURGED). */
    val ackedShredded: List<String> = emptyList(),
    val shiftLogsDeleted: List<String> = emptyList(),
    val tombstonesDeleted: Int = 0,
)

/**
 * Local retention (T2.9, 08 §3.5 `RetentionWorker` and §2.5 E5; T5.5, 10 §4.10):
 *
 * 1. TRASHED Sessions past their 24 h undo window → data key shredded, package deleted, row PURGED.
 *    The user threw these away, so the receipt rule below doesn't hold them back.
 * 2. Acked Sessions, i.e. those with a finalize receipt whose signature verified against the pinned org
 *    key (T5.4) → the same crypto-shred once the report is settled (DONE → PURGED) or
 *    [RetentionConfig.afterAckMs] after the receipt (the row keeps its review status and gets
 *    `shreddedUtcMs`; playback then has nothing local to play). **A Session without a verified receipt is
 *    never deleted here**, however old: a lost hazard report is worse than kept data (10 §4.10). This
 *    replaces ADR-0002's "DONE audio after 7 days".
 * 3. Shift logs (they hold every `location` event of the shift) of shifts that ended more than
 *    [RetentionConfig.localTrailRetentionMs] ago → deleted and shredded; a log with no shift row counts
 *    from its last write. The live shift ([liveShift]) and ACTIVE rows are never touched. Room
 *    `trail_point` rows older than the same window go too.
 * 4. PURGED tombstones older than 30 days → rows deleted.
 * 5. A WAL checkpoint, so deleted rows (zeroed by `secure_delete`) don't linger in the log.
 *
 * The data key goes first: from that moment the files are unreadable (the crypto-shred point), whether
 * or not deleting them succeeds. Each step is idempotent, so a crash in between repeats it next run.
 * [shredSession]/[shredShift] delete the key scopes (security-impl, via the SDK).
 */
class Retention(
    private val repo: SessionRepository,
    private val store: SessionFileStore,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val config: RetentionConfig = RetentionConfig(),
    private val shredSession: (SessionId) -> Unit = {},
    private val shredShift: (ShiftId) -> Unit = {},
    private val liveShift: () -> String? = { null },
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    suspend fun run(): RetentionReport {
        val now = nowUtcMs()
        val trash = repo.purgeDue().filter { it.status == SessionStatus.TRASHED }.mapNotNull { shred(it) }
        val acked = repo.ackedDue(now - config.afterAckMs).mapNotNull { shred(it) }
        val logs = shiftLogs(now)
        repo.deleteTrailBefore(now - config.localTrailRetentionMs)
        val tombstones = repo.deleteTombstones(now - config.tombstoneMs)
        try {
            if (!repo.checkpoint()) log("retention: WAL checkpoint incomplete (a reader was busy)", null)
        } catch (e: Exception) {
            log("retention: WAL checkpoint failed", e)
        }
        return RetentionReport(trash, acked, logs, tombstones)
    }

    /**
     * Key, then package, then the draft transcript and the transcript check. TRASHED and DONE rows end PURGED; an acked row still
     * in review is only marked shredded. Returns the id if the row changed.
     */
    private suspend fun shred(row: SessionEntity): String? {
        val id = SessionId(row.id)
        return try {
            if (row.status != SessionStatus.TRASHED) check(row.ackedUtcMs != null && row.receiptJws != null) { "not acked" }
            shredSession(id)
            if (!store.purge(id)) error("package still on disk")
            repo.deleteDraft(row.id)
            repo.deleteCheck(row.id)
            val changed = when (row.status) {
                SessionStatus.TRASHED, SessionStatus.DONE -> repo.transition(row.id, setOf(row.status), SessionStatus.PURGED)
                else -> repo.markShredded(row.id)
            }
            if (changed) row.id else null
        } catch (e: Exception) {
            log("retention: purge ${row.id} failed", e)
            null
        }
    }

    private suspend fun shiftLogs(now: Long): List<String> {
        val cutoff = now - config.localTrailRetentionMs
        val logs = store.shiftLogs()
        if (logs.isEmpty()) return emptyList()
        val keep = repo.activeShifts().map { it.id }.toSet() + listOfNotNull(liveShift())
        val ended = repo.shiftsEndedBefore(cutoff).map { it.id }.toSet()
        val known = ended + keep
        val due = logs.filter { (id, f) ->
            id.value !in keep && (id.value in ended || (repo.shift(id.value) == null && id.value !in known && f.lastModified() < cutoff))
        }
        return due.keys.mapNotNull { id ->
            try {
                if (!store.deleteShiftLog(id)) error("could not delete")
                shredShift(id)
                id.value
            } catch (e: Exception) {
                log("retention: shift log ${id.value} failed", e)
                null
            }
        }
    }
}
