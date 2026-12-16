package fieldvoice.capture.sdk.runtime

import fieldvoice.core.audio.chunk.EncodedChunk
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.speechEndUtcMs
import fieldvoice.core.security.KeyLockedException
import fieldvoice.storage.SealResult
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.RecordedChunk
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionPatch
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.ShiftEntity
import fieldvoice.storage.db.ShiftStatus
import kotlinx.coroutines.runBlocking

/**
 * The Room index of what capture writes (08 §3.1–3.2, T2.3 rows, wired in T2.6). The package on disk
 * stays the source of truth (08 §3.4); the index is what the uploader and the queue read. Every call is
 * best effort: a failing index must never stop a recording, and [RoomSessionIndex.reconcile] repairs
 * rows from the packages at startup.
 */
interface SessionIndex {
    /** `open.json` is written: insert the RECORDING row (and its shift row if missing). */
    fun sessionOpened(open: SessionOpen, dirPath: String)

    /** A chunk's FLAC is written and hashed: an ENCODED row the uploader can send. True if recorded. */
    fun chunkEncoded(id: SessionId, chunk: EncodedChunk): Boolean

    /** `end` is logged: RECORDING → CLOSING with the closing reason and end frame. */
    fun sessionClosing(id: SessionId, reason: EndReason, endFrame: Long)

    /** "continue" inside the window reopened the Session: CLOSING → RECORDING (08 §2.1). */
    fun sessionReopened(id: SessionId) {}

    /** The urgent hint was set (T3.6): the row is urgent, and the server is told on the next upload run. */
    fun sessionUrgent(id: SessionId) {}

    /** The sealer finished: SEALED (manifest digest, every chunk), TRASHED (cancelled, no audio) or FAILED. */
    fun sessionSealed(id: SessionId, result: SealResult)

    /** The shift ended: ENDED, or INTERRUPTED when recovery found it cut short by a process death (T2.9). */
    fun shiftClosed(shift: ShiftId, interrupted: Boolean = false)

    /** The shift log is open: the ACTIVE shift row exists from the start, not only from its first Session (T2.9). */
    fun shiftOpened(shift: ShiftRecord) {}

    /** The 60 s service heartbeat (08 §2.5 E7). */
    fun heartbeat(shift: ShiftId, utcMs: Long, monoNs: Long) {}

    /** Startup (08 §2.6 step 2–3): rows catch up with packages sealed by recovery. */
    fun reconcile(recovered: Map<SessionId, SealResult>) {}

    object None : SessionIndex {
        override fun sessionOpened(open: SessionOpen, dirPath: String) {}
        override fun chunkEncoded(id: SessionId, chunk: EncodedChunk) = false
        override fun sessionClosing(id: SessionId, reason: EndReason, endFrame: Long) {}
        override fun sessionSealed(id: SessionId, result: SealResult) {}
        override fun shiftClosed(shift: ShiftId, interrupted: Boolean) {}
    }
}

/** The shift row's start-time fields. */
data class ShiftRecord(
    val id: ShiftId,
    val toolId: String,
    val userId: String,
    val deviceId: String,
    val startedUtcMs: Long,
    val startedMonoNs: Long,
    val boot: Int,
    val tz: String,
)

/**
 * [SessionIndex] over [SessionRepository]. Blocking (the capture state thread and the SDK's io thread
 * call it; Room refuses only the main thread). The repository is resolved on first use, so building this
 * in the capture service's `onCreate` doesn't open the encrypted database on the main thread.
 */
class RoomSessionIndex(
    repo: () -> SessionRepository,
    private val store: SessionFileStore,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    /**
     * A Session was discarded after an upload may have reached the server (red team): cancel it there
     * (`CancelScheduler.enqueue`, which also drops its pending upload work).
     */
    private val cancelOnServer: (String) -> Unit = {},
) : SessionIndex {
    /** Opened on first use, on the calling (capture or io) thread. */
    private val repo by lazy(repo)

    override fun sessionOpened(open: SessionOpen, dirPath: String) = guard("open ${open.sessionId}") {
        ensureRow(open, dirPath, ShiftStatus.ACTIVE)
    }

    override fun chunkEncoded(id: SessionId, chunk: EncodedChunk): Boolean = guard("chunk ${id.value}/${chunk.seq}", false) {
        repo.recordChunk(id.value, chunk.toRecorded())
        true
    }

    override fun sessionClosing(id: SessionId, reason: EndReason, endFrame: Long) = guard("close ${id.value}") {
        repo.transition(id.value, setOf(SessionStatus.RECORDING), SessionStatus.CLOSING, SessionPatch(closingReason = reason, endFrame = endFrame))
        Unit
    }

    override fun sessionReopened(id: SessionId) = guard("reopen ${id.value}") {
        // closingReason and endFrame stay until the next close overwrites them; a RECORDING row's are ignored.
        repo.transition(id.value, setOf(SessionStatus.CLOSING), SessionStatus.RECORDING)
        Unit
    }

    override fun sessionUrgent(id: SessionId) = guard("urgent ${id.value}") {
        repo.markUrgent(id.value)
        Unit
    }

    override fun sessionSealed(id: SessionId, result: SealResult) = guard("seal ${id.value}") { applySeal(id, result) }

    override fun shiftClosed(shift: ShiftId, interrupted: Boolean) = guard("shift ${shift.value}") {
        repo.endShift(shift.value, if (interrupted) ShiftStatus.INTERRUPTED else ShiftStatus.ENDED, if (interrupted) "process_death" else null)
        Unit
    }

    override fun shiftOpened(shift: ShiftRecord) = guard("shift open ${shift.id.value}") {
        repo.openShift(
            ShiftEntity(
                id = shift.id.value, toolId = shift.toolId, userId = shift.userId, deviceId = shift.deviceId,
                startedUtcMs = shift.startedUtcMs, startedMonoNs = shift.startedMonoNs, bootCount = shift.boot, tz = shift.tz,
                status = ShiftStatus.ACTIVE, lastHeartbeatUtcMs = shift.startedUtcMs, lastHeartbeatMonoNs = shift.startedMonoNs,
            ),
        )
        Unit
    }

    override fun heartbeat(shift: ShiftId, utcMs: Long, monoNs: Long) = guard("heartbeat ${shift.value}") {
        repo.heartbeat(shift.value, utcMs, monoNs)
        Unit
    }

    /**
     * Startup (08 §2.6, §3.4): every package on disk gets a row, and a row the process died before
     * updating catches up with its package (sealed on disk but still RECORDING/CLOSING in Room). Call after
     * the unsealed packages were recovered, with their [recovered] results.
     */
    override fun reconcile(recovered: Map<SessionId, SealResult>) = guard("reconcile") {
        for (id in store.list()) {
            // A hardened package whose key is locked (T5.7) waits for the sweep after an unlock.
            val open = try { store.readOpen(id) } catch (e: KeyLockedException) { null } ?: continue
            val dir = store.dir(id).root.path
            val row = repo.get(id.value) ?: run {
                ensureRow(open, dir, ShiftStatus.INTERRUPTED)
                repo.get(id.value)
            } ?: continue
            val sealed = try { store.readManifest(id) } catch (e: KeyLockedException) { null }
            val result = recovered[id] ?: sealed?.let { SealResult.Sealed(it, alreadySealed = true) } ?: continue
            if (row.status.isOpen) applySeal(id, result)
        }
    }

    private suspend fun ensureRow(open: SessionOpen, dirPath: String, shiftStatus: ShiftStatus) {
        repo.openShift(
            ShiftEntity(
                id = open.shiftId, toolId = open.tool.id, userId = open.userId, deviceId = open.device.deviceId,
                startedUtcMs = open.createdUtcMs, startedMonoNs = open.start.monoNs, bootCount = open.boot, tz = open.tz,
                status = shiftStatus, lastHeartbeatUtcMs = open.createdUtcMs, lastHeartbeatMonoNs = open.start.monoNs,
            ),
        )
        repo.createRecording(
            SessionEntity(
                id = open.sessionId, shiftId = open.shiftId, toolId = open.tool.id, purpose = open.purpose,
                parentReportId = open.parentReportId, slot = open.slot, trigger = open.start.trigger,
                status = SessionStatus.RECORDING, statusChangedUtcMs = open.createdUtcMs, createdUtcMs = open.createdUtcMs,
                createdMonoNs = open.start.monoNs, bootCount = open.boot, epochStart = open.start.epoch, startFrame = open.start.frame,
                urgentHint = open.urgentHint == true, micRoute = open.audio?.routes?.firstOrNull()?.deviceType ?: "unknown",
                sampleRate = open.audio?.sampleRate ?: 16_000, codec = open.audio?.codec ?: "flac", dirPath = dirPath,
            ),
        )
    }

    private suspend fun applySeal(id: SessionId, result: SealResult) {
        val sid = id.value
        val open = setOf(SessionStatus.RECORDING, SessionStatus.CLOSING)
        when (result) {
            is SealResult.Sealed -> {
                val m = result.manifest
                // A package recovered after a death: the hint is in its events even if the row missed it.
                if (m.urgentHint == true) repo.markUrgent(sid)
                m.audio.chunks.forEach { c ->
                    repo.recordChunk(sid, RecordedChunk(c.seq, c.epoch, c.startFrame, c.frames, c.file, c.bytes, c.sha256))
                }
                repo.transition(sid, setOf(SessionStatus.RECORDING), SessionStatus.CLOSING)
                val digest = store.manifestSha256(id) ?: error("sealed without a manifest")
                if (repo.seal(sid, digest, SessionPatch(endFrame = m.end.frame, durationMs = m.durationMs, endReason = m.end.reason))) {
                    // T5.18: the metrics' starting points (queue lag from here; end of speech as the server computes it).
                    repo.setTiming(sid, speechEndUtcMs = m.speechEndUtcMs())
                }
            }
            // Nothing to upload: the package stays in the trash for 24 h (restorable), then is purged (T2.9).
            // Whatever already went up is cancelled on the server.
            SealResult.Cancelled -> trash(sid, open, SessionPatch())
            SealResult.NoAudio -> trash(sid, open, SessionPatch(lastError = "no audio"))
            is SealResult.Unrecoverable -> {
                repo.transition(sid, setOf(SessionStatus.RECORDING), SessionStatus.CLOSING)
                repo.transition(sid, setOf(SessionStatus.CLOSING), SessionStatus.FAILED, SessionPatch(lastError = "unrecoverable: ${result.reason}".take(500)))
            }
        }
    }

    /**
     * TRASHED, and the server told when it may have the Session: it acknowledged the opening, an upload
     * was tried (its request may have landed), or an upload run holds it right now.
     */
    private suspend fun trash(sid: String, from: Set<SessionStatus>, patch: SessionPatch) {
        val before = repo.get(sid)
        if (!repo.transition(sid, from, SessionStatus.TRASHED, patch) || before == null) return
        if (before.serverAcked || before.attempts > 0 || before.leaseOwner != null) {
            // Never uploaded again, whatever happens to the row (restore, support retry): see SessionTrash.
            runCatching { store.markWithdrawn(SessionId(sid), SessionFileStore.Withdrawal.CANCEL) }
                .onFailure { log("session index: marking $sid withdrawn failed", it) }
            cancelOnServer(sid)
        }
    }

    private fun <T> guard(what: String, fallback: T, block: suspend () -> T): T = try {
        runBlocking { block() }
    } catch (e: Exception) {
        log("session index: $what failed", e)
        fallback
    }

    private fun guard(what: String, block: suspend () -> Unit) = guard(what, Unit, block)

    private fun EncodedChunk.toRecorded() = RecordedChunk(seq, epoch, startFrame, frames, name, bytes, sha256Hex)
}
