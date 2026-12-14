package fieldvoice.storage

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionRepository

/** Local retention (08 §3.5 `RetentionWorker`, 12 R-privacy defaults). */
data class RetentionConfig(
    /** `privacy.localAudioRetentionDays`: audio of DONE Sessions is kept this long after recording. */
    val localAudioRetentionMs: Long = 7 * DAY_MS,
    /** `privacy.localTrailRetentionHours`: location kept after a shift ends ("on shift only" on the phone too). */
    val localTrailRetentionMs: Long = 12 * HOUR_MS,
    /** PURGED rows stay as tombstones this long (08 §3.1). */
    val tombstoneMs: Long = 30 * DAY_MS,
) {
    companion object {
        const val HOUR_MS = 60 * 60_000L
        const val DAY_MS = 24 * HOUR_MS
    }
}

/** What one [Retention.run] removed. */
data class RetentionReport(
    val trashPurged: List<String> = emptyList(),
    val audioPurged: List<String> = emptyList(),
    val shiftLogsDeleted: List<String> = emptyList(),
    val tombstonesDeleted: Int = 0,
)

/**
 * Local retention (T2.9, 08 §3.5 `RetentionWorker` and §2.5 E5):
 *
 * 1. TRASHED Sessions past their 24 h undo window → package deleted, data key shredded, row PURGED.
 * 2. DONE Sessions recorded more than [RetentionConfig.localAudioRetentionMs] ago → the same. Only DONE:
 *    deleting on the verified signed receipt (T5.4) is T5.5's crypto-shred, so an UPLOADED Session keeps its audio until the
 *    review settles it.
 * 3. Shift logs (they hold every `location` event of the shift) of shifts that ended more than
 *    [RetentionConfig.localTrailRetentionMs] ago → deleted and shredded; a log with no shift row counts
 *    from its last write. The live shift ([liveShift]) and ACTIVE rows are never touched. Room
 *    `trail_point` rows older than the same window go too.
 * 4. PURGED tombstones older than 30 days → rows deleted.
 *
 * Each step is idempotent: the package goes before the row changes, so a crash in between repeats the
 * delete next run. [shredSession]/[shredShift] crypto-shred the key scopes (security-impl, via the SDK).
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
        val trash = repo.purgeDue().filter { it.status == SessionStatus.TRASHED }.mapNotNull { purge(it, SessionStatus.TRASHED) }
        val audio = repo.doneBefore(now - config.localAudioRetentionMs).mapNotNull { purge(it, SessionStatus.DONE) }
        val logs = shiftLogs(now)
        repo.deleteTrailBefore(now - config.localTrailRetentionMs)
        val tombstones = repo.deleteTombstones(now - config.tombstoneMs)
        return RetentionReport(trash, audio, logs, tombstones)
    }

    private suspend fun purge(row: SessionEntity, from: SessionStatus): String? {
        val id = SessionId(row.id)
        return try {
            if (!store.purge(id)) error("package still on disk")
            shredSession(id)
            if (repo.transition(row.id, setOf(from), SessionStatus.PURGED)) row.id else null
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
