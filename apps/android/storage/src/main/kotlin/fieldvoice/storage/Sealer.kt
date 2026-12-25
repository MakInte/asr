package fieldvoice.storage

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.FrameTimeline
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.AudioSource
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionAudioFinalizer
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailSliceSource
import fieldvoice.core.security.ConsentRecord
import fieldvoice.core.security.runCatchingUnlessLocked

sealed interface SealResult {
    /** [manifest] is on disk and verifies. [alreadySealed]: nothing was done this time. */
    data class Sealed(val manifest: SessionManifest, val alreadySealed: Boolean) : SealResult

    /** The log ends with `end{reason:cancelled}`: nothing to upload (the caller discards the Session). */
    data object Cancelled : SealResult

    /** No audio survived (a manifest needs ≥ 1 chunk). */
    data object NoAudio : SealResult

    data class Unrecoverable(val reason: String) : SealResult
}

/**
 * Seals a Session package (08 §2.6). Each step checks its output first, so a re-run after process
 * death at any point finishes the job and produces the same files:
 *
 * 1. A `manifest.json` that parses and whose every file ref (events, trail, chunks) matches the bytes
 *    on disk → done.
 * 2. Audio: [audio] recovers and encodes leftover PCM parts and lists every chunk (step a), given the
 *    log's `chunk` events: a chunk whose part capture already released is just its FLAC + event (T2.9).
 * 3. Events (step b): a `chunk` event for each chunk the log doesn't mention yet (recovered parts);
 *    if the log has no `end`, one is appended with the closing reason ([EndReason.PROCESS_DEATH] by
 *    default), `end_frame` = end of the last chunk and `t_mono_ns` from that epoch's last
 *    `audio_anchor`. Then the log is closed (final fsync).
 * 4. Trail (step c): `trail.jsonl` = [trail] slice of the Session's boot over
 *    `[t_start − 90 min, t_end]`, written atomically; an existing file is kept (the trail store keeps
 *    compacting, so a re-slice could differ).
 * 5. Manifest (step e), written atomically and last. Before it, the Session takes the next `seal.seq` of its
 *    device registration ([SealChain], red team), durably; after it, the device key signs it and the JWS
 *    is kept beside it (`manifest.jws`), so finalize and discard send what was signed at the seal.
 *
 * A Session recorded before enrolment (`device_id` = [SessionFileStore.UNENROLLED]) is sealed without a
 * `seal` block and unsigned: its device id isn't known, so it can't be placed in any registration's
 * sequence, and the manifest is rewritten when it is adopted anyway. Adoption
 * ([SessionFileStore.adopt]) gives it the next seq of the enrolled registration (with the adoption time
 * as `sealed_utc_ms`) and signs it. Without a device key yet, the uploader signs at finalize.
 *
 * Step (d) (draft STT) is not done yet; (f)/(g) (Room, upload) are the caller's (T2.3/T2.6).
 * Deviation from 08 §2.6's order: the trail is written before the log is closed, because the end time
 * (from the log) bounds the slice and nothing about the trail goes into the log; the output is the same.
 */
class Sealer(
    private val store: SessionFileStore,
    private val audio: SessionAudioFinalizer,
    private val trail: TrailSliceSource,
    private val trailLookbackNs: Long = 90 * 60 * MonoNanos.PER_SECOND,
) {
    /**
     * Seals [id]. Pass the capture service's [liveLog] if it still has the Session's log open (it is
     * closed either way); otherwise the log is reopened, which recovers a torn last line.
     * [closingReason] is used only if the log has no `end` (a Session that was CLOSING when it died).
     */
    fun seal(id: SessionId, liveLog: EventLogWriter? = null, closingReason: EndReason? = null): SealResult {
        var log = liveLog
        try {
            val d = store.dir(id)
            store.readManifest(id)?.let {
                if (verify(d, it)) {
                    // A death between the manifest and its signature: sign now (the uploader would too).
                    if (store.signature(id, it) == null) store.sign(id, it)
                    return SealResult.Sealed(it, alreadySealed = true)
                }
            }
            val open = store.readOpen(id) ?: return SealResult.Unrecoverable("no ${PackageFiles.OPEN}")
            if (log == null) log = store.openEventLog(id)
            val idx = log.index

            val loggedEnd = idx.end?.body as EventBody.End?
            if (loggedEnd?.reason == EndReason.CANCELLED) return SealResult.Cancelled

            val chunks = audio.finalizeAudio(id, d.audio, idx.chunkEvents).sortedBy { it.seq }
            if (chunks.isEmpty()) return SealResult.NoAudio
            if (chunks.map { it.seq } != (1..chunks.size).toList()) {
                return SealResult.Unrecoverable("chunk seqs not 1..n: ${chunks.map { it.seq }}")
            }

            val time = SessionTimeline(open, idx)
            for (c in chunks) {
                if (c.seq in idx.chunkSeqs) continue
                log.append(
                    time.monoAt(c.epoch, c.startFrame + c.frames), open.boot,
                    EventBody.Chunk(chunkSeq = c.seq, epoch = c.epoch, startFrame = c.startFrame, frames = c.frames, sha256 = c.sha256),
                )
            }
            val endEvent = idx.end ?: run {
                val last = chunks.last()
                val frame = last.startFrame + last.frames
                log.append(
                    time.monoAt(last.epoch, frame), open.boot,
                    EventBody.End(reason = closingReason ?: EndReason.PROCESS_DEATH, epoch = last.epoch, endFrame = frame),
                )
            }
            val end = endEvent.body as EventBody.End
            val endMono = maxOf(endEvent.tMonoNs, open.start.monoNs)

            val trailFrom = maxOf(0L, open.start.monoNs - trailLookbackNs)
            if (!d.trail.exists()) {
                val points = trail.slice(open.boot, trailFrom, endMono)
                    .filter { it.boot == open.boot && it.tMonoNs in trailFrom..endMono }
                    .sortedBy { it.tMonoNs }
                val bytes = points.joinToString("") { FieldVoiceJson.encodeToString(TrailPoint.serializer(), it) + "\n" }.toByteArray()
                PackageIo.writeAtomically(store.cipher, d.trail, d.aad(PackageFiles.TRAIL), bytes)
            }

            log.close()

            val eventsRef = ref(d, PackageFiles.EVENTS)
            val trailRef = ref(d, PackageFiles.TRAIL)
            val unsealed = manifest(open, idx, end, endMono, chunks, eventsRef, trailRef, trailFrom).copy(enc = store.encFor(id))
            // The seq is durable before the manifest exists: a death here skips a number, never repeats one.
            val manifest = store.assignSeal(unsealed)
            val bytes = (FieldVoiceJson.encodeToString(SessionManifest.serializer(), manifest) + "\n").toByteArray()
            PackageIo.writeAtomically(store.cipher, d.manifest, d.aad(PackageFiles.MANIFEST), bytes)
            store.sign(id, manifest)
            return SealResult.Sealed(manifest, alreadySealed = false)
        } finally {
            log?.close()
        }
    }

    /** Process-death path of 08 §2.6 step 2: same as [seal] with no live log. */
    fun recover(id: SessionId, closingReason: EndReason? = null): SealResult = seal(id, null, closingReason)

    /** True if [id]'s manifest exists and every file it names matches its bytes and hash. */
    fun verify(id: SessionId): Boolean = store.readManifest(id)?.let { verify(store.dir(id), it) } ?: false

    private fun verify(d: SessionDir, m: SessionManifest): Boolean = runCatchingUnlessLocked {
        fun same(name: String, bytes: Long, sha: String, lines: Int?): Boolean {
            val f = java.io.File(d.root, name)
            if (!f.exists()) return false
            val dg = PackageIo.digest(PackageIo.readPlain(store.cipher, f, d.aad(name)))
            return dg.bytes == bytes && dg.sha256 == sha && (lines == null || lines == dg.lines)
        }
        val files = listOfNotNull(m.files.events, m.files.trail, m.files.draft)
        m.sessionId == d.id.value &&
            files.all { same(it.name, it.bytes, it.sha256, it.lines) } &&
            m.audio.chunks.all { same(it.file, it.bytes, it.sha256, null) }
    }.getOrDefault(false)

    private fun ref(d: SessionDir, name: String): SessionManifest.FileRef {
        val dg = PackageIo.digest(PackageIo.readPlain(store.cipher, java.io.File(d.root, name), d.aad(name)))
        return SessionManifest.FileRef(name = name, bytes = dg.bytes, sha256 = dg.sha256, lines = dg.lines)
    }

    private fun manifest(
        open: SessionOpen,
        idx: LogIndex,
        end: EventBody.End,
        endMono: Long,
        chunks: List<SessionManifest.ChunkEntry>,
        events: SessionManifest.FileRef,
        trailRef: SessionManifest.FileRef,
        trailFrom: Long,
    ): SessionManifest {
        val a = open.audio ?: SessionOpen.Audio("flac", 16_000, 1, 16, AudioSource.VOICE_RECOGNITION, 30_000)
        return SessionManifest(
            schemaVersion = open.schemaVersion,
            sessionId = open.sessionId,
            shiftId = open.shiftId,
            purpose = open.purpose,
            tool = open.tool,
            app = open.app,
            device = open.device,
            userId = open.userId,
            tz = open.tz,
            boot = open.boot,
            createdUtcMs = open.createdUtcMs,
            start = open.start,
            end = SessionManifest.End(
                reason = end.reason, monoNs = endMono, epoch = end.epoch, frame = end.endFrame,
                speechEndFrame = end.phrase?.startFrame,
            ),
            audio = SessionManifest.Audio(
                codec = a.codec, sampleRate = a.sampleRate, channels = a.channels, bits = a.bits, source = a.source,
                chunkMs = a.chunkMs, chunks = chunks, routes = routes(a.routes, idx.routes), gapsMsTotal = idx.gapsMsTotal,
            ),
            engines = open.engines,
            files = SessionManifest.Files(events = events, trail = trailRef),
            privacy = open.privacy,
            parentReportId = open.parentReportId,
            slot = open.slot,
            orgId = open.orgId,
            locale = open.locale,
            durationMs = (endMono - open.start.monoNs) / MonoNanos.PER_MS,
            urgentHint = if (idx.urgentHint) true else open.urgentHint,
            location = SessionManifest.LocationInfo(
                permission = open.location?.permission,
                servicesOn = open.location?.servicesOn,
                trailFromMonoNs = trailFrom,
                trailPoints = trailRef.lines,
            ),
        )
    }
}

/** The route at open (the epoch the Session started in) plus every `audio_epoch` the log saw; the log wins. */
private fun routes(atOpen: List<SessionManifest.Route>?, logged: List<SessionManifest.Route>): List<SessionManifest.Route>? =
    (atOpen.orEmpty() + logged).associateBy { it.epoch }.values.sortedBy { it.epoch }.ifEmpty { null }

/** Frame → mono for one Session: latest `audio_anchor` of the epoch, else the start, else the last event seen. */
private class SessionTimeline(private val open: SessionOpen, private val idx: LogIndex) {
    fun monoAt(epoch: Int, frame: Long): Long {
        val anchor = idx.anchor(epoch)?.takeIf { it.boot == open.boot }
        val t = when {
            anchor != null -> FrameTimeline.of(anchor).monoAt(FramePos(frame)).value
            epoch == open.start.epoch ->
                FrameTimeline(FramePos(open.start.frame), MonoNanos(open.start.monoNs)).monoAt(FramePos(frame)).value
            else -> idx.maxMonoNs(open.boot) ?: open.start.monoNs
        }
        return maxOf(t, open.start.monoNs)
    }
}

/**
 * The Session's `privacy` block. Its notice version comes from `ConsentRecorder` (T2.8); Start shift is
 * blocked until the worker accepted the current notice, so "unrecorded" appears only in tests and in
 * Sessions written before T2.8.
 */
object PrivacyDefaults {
    const val CONSENT_NOTICE_UNRECORDED = "unrecorded"
    const val RETENTION_STANDARD = "standard"

    fun placeholder() = SessionManifest.Privacy(consentNoticeVersion = CONSENT_NOTICE_UNRECORDED, retentionClass = RETENTION_STANDARD)

    fun of(consent: ConsentRecord?) = SessionManifest.Privacy(
        consentNoticeVersion = consent?.version ?: CONSENT_NOTICE_UNRECORDED,
        retentionClass = RETENTION_STANDARD,
    )
}
