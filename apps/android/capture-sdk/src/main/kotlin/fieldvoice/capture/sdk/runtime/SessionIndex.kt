package fieldvoice.capture.sdk.runtime

import fieldvoice.core.audio.chunk.EncodedChunk
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionStatus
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

    /** The sealer finished: SEALED (manifest digest, every chunk), TRASHED (cancelled, no audio) or FAILED. */
    fun sessionSealed(id: SessionId, result: SealResult)

    fun shiftClosed(shift: ShiftId)

    object None : SessionIndex {
        override fun sessionOpened(open: SessionOpen, dirPath: String) {}
        override fun chunkEncoded(id: SessionId, chunk: EncodedChunk) = false
        override fun sessionClosing(id: SessionId, reason: EndReason, endFrame: Long) {}
        override fun sessionSealed(id: SessionId, result: SealResult) {}
        override fun shiftClosed(shift: ShiftId) {}
    }
}

/**
 * [SessionIndex] over [SessionRepository]. Blocking (the capture state thread and the SDK's io thread
 * call it; Room refuses only the main thread). The repository is resolved on first use, so building this
 * in the capture service's `onCreate` doesn't open the encrypted database on the main thread.
 */
class RoomSessionIndex(
    repo: () -> SessionRepository,
    private val store: SessionFileStore,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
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

    override fun sessionSealed(id: SessionId, result: SealResult) = guard("seal ${id.value}") { applySeal(id, result) }

    override fun shiftClosed(shift: ShiftId) = guard("shift ${shift.value}") {
        repo.endShift(shift.value)
        Unit
    }

    /**
     * Startup (08 §2.6, §3.4): every package on disk gets a row, and a row the process died before
     * updating catches up with its package (sealed on disk but still RECORDING/CLOSING in Room). Call after
     * the unsealed packages were recovered, with their [recovered] results.
     */
    fun reconcile(recovered: Map<SessionId, SealResult>) = guard("reconcile") {
        for (id in store.list()) {
            val open = store.readOpen(id) ?: continue
            val dir = store.dir(id).root.path
            val row = repo.get(id.value) ?: run {
                ensureRow(open, dir, ShiftStatus.INTERRUPTED)
                repo.get(id.value)
            } ?: continue
            val result = recovered[id] ?: store.readManifest(id)?.let { SealResult.Sealed(it, alreadySealed = true) } ?: continue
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
                m.audio.chunks.forEach { c ->
                    repo.recordChunk(sid, RecordedChunk(c.seq, c.epoch, c.startFrame, c.frames, c.file, c.bytes, c.sha256))
                }
                repo.transition(sid, setOf(SessionStatus.RECORDING), SessionStatus.CLOSING)
                val digest = store.manifestSha256(id) ?: error("sealed without a manifest")
                repo.seal(sid, digest, SessionPatch(endFrame = m.end.frame, durationMs = m.durationMs, endReason = m.end.reason))
            }
            // Nothing to upload: the package stays in the trash for 24 h (restorable), then is purged (T2.9).
            SealResult.Cancelled -> repo.transition(sid, open, SessionStatus.TRASHED)
            SealResult.NoAudio -> repo.transition(sid, open, SessionStatus.TRASHED, SessionPatch(lastError = "no audio"))
            is SealResult.Unrecoverable -> {
                repo.transition(sid, setOf(SessionStatus.RECORDING), SessionStatus.CLOSING)
                repo.transition(sid, setOf(SessionStatus.CLOSING), SessionStatus.FAILED, SessionPatch(lastError = "unrecoverable: ${result.reason}".take(500)))
            }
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
