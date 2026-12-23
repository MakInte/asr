package fieldvoice.sync.upload

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionLifecycle
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.telemetry.MetricAttr
import fieldvoice.core.telemetry.Metrics
import fieldvoice.core.telemetry.PhoneMetric
import fieldvoice.storage.PackageFiles
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.AudioChunkEntity
import fieldvoice.storage.db.ChunkStatus
import fieldvoice.storage.db.RecordedChunk
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionPatch
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.FinalizeRequest
import fieldvoice.sync.api.FinalizeResponse
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.api.UploadResult
import fieldvoice.sync.trust.ReceiptVerdict
import fieldvoice.sync.trust.UploadTrust
import fieldvoice.sync.trust.manifestSha256
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest

/** The enrolled user (Keycloak `sub`) and server device id, once signed in and registered (T2.5). */
data class UploadIdentity(val userId: String, val deviceId: String)

/**
 * Uploads one Session package (08 §1.7, §3.5), idempotently. Both uploaders call it: the in-service
 * uploader during a shift and [SessionSyncWorker] after it (F4). The Room lease (T2.3) decides which one
 * works on a Session; the server's idempotency (same bytes → 200 duplicate) makes any repeat harmless.
 *
 * Order (T2.4 contract, `schemas/openapi.yaml`):
 * 1. Take the lease (2 min, renewed before every request).
 * 2. A Session recorded before enrolment (`unenrolled`) waits for an [identity], then is adopted:
 *    `open.json` (and the manifest, once sealed) are rewritten to the enrolled user and device.
 * 3. `PUT /sessions/{sid}` with `open.json` unless the row is `serverAcked`. A row that turned urgent after
 *    the start is unacknowledged again (T3.6): the repeat open carries `urgent_hint`, and the server upgrades.
 * 4. An urgent Session's lead-in once ([leadIn], [LeadIn]): the trail around the hint as a trail batch, so
 *    the server places the fault before the seal (SEC-29: report-attached, whatever the org's setting).
 *    While RECORDING: `PUT` every ENCODED chunk in seq order; for an urgent Session also the events so far
 *    ([liveEvents], `PUT partial-events`, T3.6 hazard fast path); then [SyncOutcome.MoreLater].
 * 5. Sealed: SEALED → UPLOADING; chunk rows reconciled with the manifest (recovered chunks); chunks;
 *    `events.jsonl` in line-aligned parts of at most [eventsPartBytes]; the trail slice as one trail
 *    batch keyed by the Session id; `draft.json` if the manifest lists it (T5.17, best effort); `POST finalize` with the sealed manifest and its signature by the device
 *    key (T5.4), the JWS made at the seal when there is one (red team). 200 with a receipt that [trust] verifies (the pinned org key, or one it endorsed) and that
 *    names this manifest and its chunks → UPLOADED and acked (`ackedUtcMs`, `receiptJws`: what lets retention
 *    crypto-shred it, T5.5); a receipt that doesn't verify keeps the Session
 *    UPLOADING and retries after [RECEIPT_RETRY_MS] (the server's finalize is idempotent and signs again).
 *    202 → the listed parts are sent again once, then retry. A chunk PUT answered 409 `chunk_digest_mismatch`
 *    before finalize (another caller stored other bytes at that seq) is not a failure: finalize, which the
 *    signed manifest makes the authority, deletes those bytes and lists the seq in its 202 (contract §4). After the commit, [afterCommit] schedules the
 *    result fetch (T4.2); a lost schedule is caught by the sweep (Sessions UPLOADED without a report).
 *
 * The upload-only client ([api]) is the only credential it holds (12 R5/R6). Blocking HTTP runs in
 * [runInterruptible], so cancelling the caller (a worker stopped for quota) interrupts the call; the lease
 * is always released.
 */
class SessionUploader(
    private val repo: SessionRepository,
    private val store: SessionFileStore,
    private val api: () -> UploadClient?,
    private val identity: () -> UploadIdentity?,
    /** Signs manifests and verifies receipts (T5.4); null until the device key and a pinned key exist. */
    private val trust: () -> UploadTrust?,
    private val log: (String) -> Unit = {},
    private val eventsPartBytes: Int = DEFAULT_EVENTS_PART_BYTES,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    /** The capture service's in-memory copy of an open Session's events (T3.6); null when not recording here. */
    private val liveEvents: (String) -> ByteArray? = { null },
    /** The phone's trail points of `boot` in `[from, to]` mono ns, for an urgent Session's lead-in; null when
     *  this process has no trail (not the capturing process, or after a restart). */
    private val leadIn: (boot: Int, fromNs: Long, toNs: Long) -> List<TrailPoint>? = { _, _, _ -> null },
    /** The Session is UPLOADED (committed): schedule its result fetch (T4.2, 08 §3.5 step 6). */
    private val afterCommit: (String) -> Unit = {},
    /** The phone's metrics (T5.18): the queue lag of each committed Session. */
    private val metrics: Metrics = Metrics.NONE,
    /** The server accepted the Session's open: photos taken during it can go now (Rscribe T7.7). */
    private val afterOpen: (String) -> Unit = {},
) {
    suspend fun syncOnce(id: String, owner: String): SyncOutcome {
        if (!repo.acquireLease(id, owner)) {
            val row = repo.get(id) ?: return SyncOutcome.Done
            return if (row.status in SessionLifecycle.UPLOADABLE) SyncOutcome.Leased else SyncOutcome.Done
        }
        return try {
            Run(id, owner).go()
        } catch (e: IOException) {
            // A package file can't be read now (key unavailable, disk): transient for all we know.
            SyncOutcome.Retry(null, "local read: ${e.message}").also { repo.recordAttempt(id, it.reason) }
        } finally {
            withContext(NonCancellable) { repo.releaseLease(id, owner) }
        }
    }

    private inner class Run(private val id: String, private val owner: String) {
        private val sid = SessionId(id)
        private lateinit var client: UploadClient
        private lateinit var signer: UploadTrust
        private lateinit var open: SessionOpen
        private var reopened = false
        private var resigned = false

        suspend fun go(): SyncOutcome {
            val row = repo.get(id) ?: return SyncOutcome.Done
            if (row.status !in SessionLifecycle.UPLOADABLE) return SyncOutcome.Done
            // Cancelled or discarded on the server (red team): never sent again, whatever the row says.
            if (store.withdrawn(sid) != null) return keptOnPhone(row.status)
            client = api() ?: return SyncOutcome.WaitForSignIn("upload client not configured")
            open = store.readOpen(sid) ?: return fail(row.status, "no ${PackageFiles.OPEN}", bug = true)
            if (open.userId == SessionFileStore.UNENROLLED || open.device.deviceId == SessionFileStore.UNENROLLED) {
                val who = identity() ?: return SyncOutcome.WaitForSignIn("recorded before enrolment; not registered yet")
                store.adopt(sid, who.userId, who.deviceId)
                store.manifestSha256(sid)?.let { repo.setManifestSha256(id, it) }
                open = store.readOpen(sid)!!
                log("adopted $id for ${who.deviceId}")
            }
            if (!row.serverAcked) openSession()?.let { return it }
            if (repo.get(id)?.urgentHint == true) uploadLeadIn()?.let { return it }

            if (row.status == SessionStatus.RECORDING) {
                uploadChunks()?.let { return it }
                if (row.urgentHint) uploadPartialEvents()?.let { return it }
                val now = repo.get(id) ?: return SyncOutcome.Done
                if (now.status == SessionStatus.RECORDING) return SyncOutcome.MoreLater
                if (now.status !in SessionLifecycle.UPLOADABLE) return SyncOutcome.Done
                return sealed(now.status)
            }
            return sealed(row.status)
        }

        private suspend fun sealed(status: SessionStatus): SyncOutcome {
            if (status == SessionStatus.SEALED &&
                !repo.transition(id, setOf(SessionStatus.SEALED), SessionStatus.UPLOADING, leaseOwner = owner)
            ) {
                return SyncOutcome.Leased
            }
            val m = store.readManifest(sid) ?: return fail(SessionStatus.UPLOADING, "sealed without a readable manifest", bug = true)
            reconcile(m)?.let { return it }
            uploadChunks()?.let { return it }
            val parts = eventParts(m) ?: return fail(SessionStatus.UPLOADING, "events.jsonl does not match the manifest", bug = true)
            parts.forEachIndexed { i, p -> uploadEventsPart(i + 1, p, force = false)?.let { return it } }
            uploadTrail(m)?.let { return it }
            uploadDraft(m)?.let { return it }
            return finalize(m, parts)
        }

        /** Manifest chunks the index lacks (recovered after process death) get their rows first. */
        private suspend fun reconcile(m: SessionManifest): SyncOutcome? {
            val rows = repo.chunks(id).associateBy { it.seq }
            for (c in m.audio.chunks) {
                val r = rows[c.seq]
                if (r != null && r.sha256 == c.sha256 && r.status != ChunkStatus.WRITING && r.status != ChunkStatus.PART_CLOSED) continue
                try {
                    repo.recordChunk(id, RecordedChunk(c.seq, c.epoch, c.startFrame, c.frames, c.file, c.bytes, c.sha256))
                } catch (e: IllegalStateException) {
                    return fail(SessionStatus.UPLOADING, "chunk ${c.seq}: ${e.message}", bug = true)
                }
            }
            return null
        }

        /** `open.json`, with `urgent_hint` if the row turned urgent after the start (T3.6). */
        /**
         * Before every request: the lease is still ours, and the Session is still to be uploaded. One
         * discarded meanwhile ("cancel recording", Trash) gets nothing more sent (red team).
         */
        private suspend fun stillOurs(): SyncOutcome? {
            if (!repo.renewLease(id, owner)) return SyncOutcome.Leased
            val status = repo.get(id)?.status
            if (status !in SessionLifecycle.UPLOADABLE) {
                log("$id: $status while uploading; stopped")
                return SyncOutcome.Done
            }
            return null
        }

        private suspend fun openSession(): SyncOutcome? {
            stillOurs()?.let { return it }
            val urgent = repo.get(id)?.urgentHint == true
            val body = if (urgent && open.urgentHint != true) open.copy(urgentHint = true) else open
            return when (val r = call { client.putSession(body) }) {
                is ApiResult.Ok -> {
                    repo.markServerAcked(id, urgentSent = body.urgentHint == true)
                    afterOpen(id)
                    null
                }
                is ApiFailure -> handle(UploadStep.OPEN, r) { null }
            }
        }

        /**
         * An urgent Session's events so far (T3.6), when they changed since the last copy. Best effort: the
         * sealed parts carry the same events, so a refusal is logged and the upload goes on; only a
         * transient failure (or a lost credential) waits and retries like any request.
         */
        private suspend fun uploadPartialEvents(): SyncOutcome? {
            val bytes = liveEvents(id)?.takeIf { it.isNotEmpty() } ?: return null
            val sha = sha256Hex(bytes)
            if (repo.file(id, PARTIAL_EVENTS_NAME)?.sha256 == sha) return null
            stillOurs()?.let { return it }
            return when (val r = call { client.putPartialEvents(id, bytes) }) {
                is ApiResult.Ok -> { repo.markFileUploaded(id, PARTIAL_EVENTS_NAME, sha, bytes.size.toLong()); null }
                is ApiFailure -> when (RetryTable.decide(UploadStep.EVENTS, r)) {
                    is RetryDecision.Retry, RetryDecision.SignIn -> handle(UploadStep.EVENTS, r) { null }
                    else -> { log("$id: partial events refused (${describe(r)}); the sealed parts carry them"); null }
                }
            }
        }

        /**
         * An urgent Session's lead-in ([LeadIn]), once. Best effort like the partial events: the sealed trail
         * slice carries the same points, so a refusal is logged and not tried again; a transient failure (or a
         * lost credential) waits and retries. No points here (no fix yet, another process): tried next time.
         */
        private suspend fun uploadLeadIn(): SyncOutcome? {
            if (repo.file(id, LEAD_IN_NAME) != null) return null
            val start = open.start.monoNs
            val points = leadIn(open.boot, maxOf(0L, start - LeadIn.BEFORE_NS), start + LeadIn.AFTER_NS)
                ?.filter { it.boot == open.boot }?.takeIf { it.isNotEmpty() } ?: return null
            stillOurs()?.let { return it }
            val batch = LeadIn.batchId(id)
            return when (val r = call { client.putTrailBatch(open.device.deviceId, batch, points) }) {
                is UploadResult.Stored<*>, is UploadResult.Duplicate<*> -> { repo.markFileUploaded(id, LEAD_IN_NAME, batch, points.size.toLong()); null }
                is UploadResult.Conflict -> if (abandoned(r.problem)) abandonedOnServer() else {
                    log("$id: lead-in refused (409 ${r.problem?.code ?: "conflict"})"); repo.markFileUploaded(id, LEAD_IN_NAME, batch, 0); null
                }
                is ApiFailure -> when (RetryTable.decide(UploadStep.TRAIL, r)) {
                    is RetryDecision.Retry, RetryDecision.SignIn -> handle(UploadStep.TRAIL, r) { null }
                    else -> { log("$id: lead-in refused (${describe(r)}); the sealed slice carries it"); repo.markFileUploaded(id, LEAD_IN_NAME, batch, 0); null }
                }
            }
        }

        /** Every ENCODED chunk in seq order. Null when all are on the server. */
        private suspend fun uploadChunks(): SyncOutcome? {
            val all = repo.chunks(id)
            for (c in all.filter { it.status == ChunkStatus.ENCODED }) {
                uploadChunk(c, all)?.let { return it }
            }
            return null
        }

        private suspend fun uploadChunk(c: AudioChunkEntity, all: List<AudioChunkEntity>): SyncOutcome? {
            stillOurs()?.let { return it }
            val name = c.flacPath ?: CHUNK_NAME.format(c.seq)
            val hardened = store.encFor(sid) != null
            val bytes = if (hardened) {
                // FVE1 as stored (T5.8): the server's test decrypt checks it against the manifest's plaintext digest.
                store.readPackageFileAsStored(sid, name) ?: return fail(current(), "local chunk ${c.seq} is missing", bug = true)
            } else {
                store.readPackageFile(sid, name).also { plain ->
                    if (c.sha256 != null && sha256Hex(plain) != c.sha256) {
                        return fail(current(), "local chunk ${c.seq} does not match its recorded digest", bug = true)
                    }
                }
            }
            val rate = open.audio?.sampleRate ?: SAMPLE_RATE
            val offsetMs = all.filter { it.seq < c.seq }.sumOf { it.frames } * 1000 / rate
            val durationMs = maxOf(1L, c.frames * 1000 / rate)
            return when (val r = call { client.putChunk(id, c.seq, bytes, offsetMs, durationMs, encrypted = hardened) }) {
                is UploadResult.Stored<*>, is UploadResult.Duplicate<*> -> { repo.markChunkUploaded(id, c.seq); null }
                is UploadResult.Conflict -> if (abandoned(r.problem)) {
                    abandonedOnServer()
                } else if (r.problem?.code == CHUNK_DIGEST_MISMATCH) {
                    // Squatted (contract §4): someone stored other bytes at this seq first. The signed manifest
                    // is the authority: finalize deletes them and lists the seq as missing, and the 202 path
                    // sends ours. Counted as sent until then, so a recording Session doesn't PUT it every kick.
                    log("$id: chunk ${c.seq} holds other bytes on the server; finalize will ask for ours")
                    repo.markChunkUploaded(id, c.seq)
                    null
                } else {
                    fail(current(), "409 ${r.problem?.code ?: "conflict"} on chunk ${c.seq}", bug = true)
                }
                is ApiFailure -> handle(UploadStep.CHUNK, r) { uploadChunk(c, all) }
            }
        }

        /** `events.jsonl` split at line ends into parts of at most [eventsPartBytes]; null if it doesn't match the manifest. */
        private fun eventParts(m: SessionManifest): List<ByteArray>? {
            val bytes = store.readPackageFile(sid, m.files.events.name)
            if (bytes.size.toLong() != m.files.events.bytes || sha256Hex(bytes) != m.files.events.sha256) return null
            return splitLines(bytes, eventsPartBytes)
        }

        private suspend fun uploadEventsPart(part: Int, bytes: ByteArray, force: Boolean): SyncOutcome? {
            val name = EVENTS_PART_NAME.format(part)
            val sha = sha256Hex(bytes)
            if (!force && repo.file(id, name)?.sha256 == sha) return null
            stillOurs()?.let { return it }
            return when (val r = call { client.putEvents(id, part, bytes) }) {
                is UploadResult.Stored<*>, is UploadResult.Duplicate<*> -> { repo.markFileUploaded(id, name, sha, bytes.size.toLong()); null }
                is UploadResult.Conflict -> if (abandoned(r.problem)) {
                    abandonedOnServer()
                } else if (r.problem?.code == CHUNK_DIGEST_MISMATCH) {
                    // Squatted, like a chunk (contract §4): finalize drops parts that don't join into the
                    // signed manifest's files.events and lists them as missing; the 202 path sends ours.
                    log("$id: events part $part holds other bytes on the server; finalize will ask for ours")
                    repo.markFileUploaded(id, name, sha, bytes.size.toLong())
                    null
                } else {
                    fail(SessionStatus.UPLOADING, "409 ${r.problem?.code ?: "conflict"} on events part $part", bug = true)
                }
                is ApiFailure -> handle(UploadStep.EVENTS, r) { uploadEventsPart(part, bytes, force) }
            }
        }

        /** The Session's trail slice as one batch, `batch_id` = the Session id (a ULID, unique per device). */
        private suspend fun uploadTrail(m: SessionManifest): SyncOutcome? {
            val ref = m.files.trail ?: return null
            val bytes = store.readPackageFile(sid, ref.name)
            val sha = sha256Hex(bytes)
            if (sha != ref.sha256) return fail(SessionStatus.UPLOADING, "trail.jsonl does not match the manifest", bug = true)
            if (repo.file(id, TRAIL_NAME)?.sha256 == sha) return null
            val points = String(bytes, Charsets.UTF_8).split('\n').filter { it.isNotBlank() }
                .map { FieldVoiceJson.decodeFromString(TrailPoint.serializer(), it) }
            if (points.isEmpty()) {
                repo.markFileUploaded(id, TRAIL_NAME, sha, 0)
                return null
            }
            stillOurs()?.let { return it }
            return when (val r = call { client.putTrailBatch(m.device.deviceId, id, points) }) {
                is UploadResult.Stored<*>, is UploadResult.Duplicate<*> -> { repo.markFileUploaded(id, TRAIL_NAME, sha, bytes.size.toLong()); null }
                is UploadResult.Conflict -> if (abandoned(r.problem)) abandonedOnServer()
                    else fail(SessionStatus.UPLOADING, "409 ${r.problem?.code ?: "conflict"} on the trail batch", bug = true)
                is ApiFailure -> handle(UploadStep.TRAIL, r) { uploadTrail(m) }
            }
        }

        /**
         * `draft.json` when the manifest lists it (T5.17). Optional on the server, so best effort like the
         * partial events: a refusal is logged and the upload goes on (finalize then says whether the server
         * agrees with the manifest); a transient failure waits and retries like any request.
         */
        private suspend fun uploadDraft(m: SessionManifest): SyncOutcome? {
            val ref = m.files.draft ?: return null
            if (m.enc != null) return null // never listed for a hardened Session; and never sent in plaintext
            val bytes = runCatching { store.readPackageFile(sid, ref.name) }.getOrNull()
            val sha = bytes?.let(::sha256Hex)
            if (bytes == null || sha != ref.sha256 || bytes.size.toLong() != ref.bytes) {
                // The report doesn't depend on it: say so and commit without it.
                log("bug: $id: draft.json is missing or does not match the manifest; finalizing without it")
                return null
            }
            if (repo.file(id, DRAFT_NAME)?.sha256 == sha) return null
            stillOurs()?.let { return it }
            return when (val r = call { client.putDraft(id, bytes) }) {
                is UploadResult.Stored<*>, is UploadResult.Duplicate<*> -> { repo.markFileUploaded(id, DRAFT_NAME, sha, bytes.size.toLong()); null }
                is UploadResult.Conflict -> if (abandoned(r.problem)) abandonedOnServer() else { log("$id: draft refused (409 ${r.problem?.code ?: "conflict"})"); null }
                is ApiFailure -> when (RetryTable.decide(UploadStep.DRAFT, r)) {
                    is RetryDecision.Retry, RetryDecision.SignIn -> handle(UploadStep.DRAFT, r) { null }
                    // 404 too: a server without the route (older than T5.17) must not fail the report; a
                    // Session the server really lost is re-opened by finalize.
                    else -> { log("$id: draft refused (${describe(r)})"); null }
                }
            }
        }

        private suspend fun finalize(m: SessionManifest, parts: List<ByteArray>, resent: Boolean = false): SyncOutcome {
            stillOurs()?.let { return it }
            // Only the commit needs it: chunks go up before enrolment finishes pinning anything.
            signer = trust() ?: return SyncOutcome.WaitForSignIn("no device key or pinned receipt key yet")
            // The JWS made at the seal (red team); a Session sealed before that, or whose stored JWS the server
            // refused once (the device key changed since), is signed now and the new JWS kept.
            val stored = if (resigned) null else store.signature(sid, m)
            val jws = stored ?: try {
                signer.signManifest(m).also { runCatching { store.saveSignature(sid, m, it) } }
            } catch (e: RuntimeException) { // the Keystore key is gone or unusable: nothing a retry fixes soon
                return SyncOutcome.Retry(null, "signing the manifest: ${e.message}").also { repo.recordAttempt(id, it.reason) }
            }
            return when (val r = call { client.finalizeSession(id, FinalizeRequest(m, jws, parts.size)) }) {
                is ApiResult.Ok -> finalized(m, parts, r.value, r.status, resent)
                is ApiFailure -> if (stored != null && r is ApiFailure.Http && r.status == 422 && r.problem?.code == SIGNATURE_INVALID) {
                    resigned = true
                    log("$id: the JWS made at the seal was refused; signing again with the current key")
                    finalize(m, parts, resent)
                } else {
                    handle(UploadStep.FINALIZE, r) { finalize(m, parts, resent) } ?: SyncOutcome.Retry(null, "finalize")
                }
            }
        }

        private suspend fun finalized(m: SessionManifest, parts: List<ByteArray>, res: FinalizeResponse, status: Int, resent: Boolean): SyncOutcome {
            val unsigned = res.receipt
            if (status == 200 && unsigned != null) {
                val receipt = when (val v = signer.verifyReceipt(unsigned)) {
                    is ReceiptVerdict.Verified -> v.receipt
                    is ReceiptVerdict.Rejected -> {
                        // Not the org's key: as good as no answer. Keep everything and ask again later.
                        val reason = "finalize receipt rejected: ${v.reason}"
                        log("$id: $reason")
                        repo.recordAttempt(id, reason, nowUtcMs() + RECEIPT_RETRY_MS)
                        return SyncOutcome.Retry(RECEIPT_RETRY_MS, reason)
                    }
                }
                if (receipt.sessionId != id) return fail(SessionStatus.UPLOADING, "the signed receipt is for ${receipt.sessionId}", bug = true)
                if (receipt.manifestSha256 != manifestSha256(m)) return fail(SessionStatus.UPLOADING, "the signed receipt names another manifest", bug = true)
                val expected = m.audio.chunks.associate { it.seq to it.sha256 }
                val got = receipt.chunks.associate { it.seq to it.sha256 }
                if (expected != got) return fail(SessionStatus.UPLOADING, "receipt chunks differ from the manifest", bug = true)
                // Verified (T5.4): the Session is acked. That is the only thing that lets retention
                // crypto-shred it later (T5.5, 10 §4.10); the receipt is kept as the proof.
                val now = nowUtcMs()
                val ok = repo.transition(
                    id, setOf(SessionStatus.UPLOADING), SessionStatus.UPLOADED,
                    SessionPatch(committedUtcMs = now, ackedUtcMs = now, receiptJws = checkNotNull(unsigned.jws)), leaseOwner = owner,
                )
                if (ok) runCatching { afterCommit(id) }.onFailure { log("$id: scheduling the result fetch failed: $it") }
                if (ok) queueLag(id, now)
                return if (ok) SyncOutcome.Done else SyncOutcome.Leased
            }
            // 202: the server lacks parts we believed stored. Send exactly those again, once.
            if (resent) return SyncOutcome.Retry(MISSING_PARTS_RETRY_MS, "finalize 202: missing ${res.session.missing} / events ${res.session.missingEventParts}")
            val rows = repo.chunks(id)
            for (seq in res.session.missing.orEmpty()) {
                val c = rows.firstOrNull { it.seq == seq } ?: return fail(SessionStatus.UPLOADING, "server misses chunk $seq we don't have", bug = true)
                uploadChunk(c, rows)?.let { return it }
            }
            for (part in res.session.missingEventParts.orEmpty()) {
                val bytes = parts.getOrNull(part - 1) ?: return fail(SessionStatus.UPLOADING, "server misses events part $part", bug = true)
                uploadEventsPart(part, bytes, force = true)?.let { return it }
            }
            return finalize(m, parts, resent = true)
        }

        /**
         * Applies the retry table. [again] re-runs the step after a successful re-open (404); its own
         * result is returned. Null means "carry on" (only possible through [again]).
         */
        private suspend fun handle(step: UploadStep, f: ApiFailure, again: suspend () -> SyncOutcome?): SyncOutcome? =
            if (f is ApiFailure.Http && f.status == 409 && abandoned(f.problem)) abandonedOnServer()
            else when (val d = RetryTable.decide(step, f)) {
                is RetryDecision.Retry -> {
                    val reason = "$step: ${describe(f)}"
                    repo.recordAttempt(id, reason, d.afterMs?.let { nowUtcMs() + it })
                    SyncOutcome.Retry(d.afterMs, reason)
                }
                RetryDecision.SignIn -> {
                    repo.recordAttempt(id, "$step: ${describe(f)}")
                    SyncOutcome.WaitForSignIn(describe(f))
                }
                RetryDecision.Reopen ->
                    if (reopened) {
                        fail(current(), "404 on $step after re-opening the session", bug = true)
                    } else {
                        reopened = true
                        log("$id: 404 on $step, opening the session again")
                        openSession() ?: again()
                    }
                is RetryDecision.Fail -> fail(current(), d.reason, d.bugAlarm)
            }

        private suspend fun current(): SessionStatus = repo.get(id)?.status ?: SessionStatus.UPLOADING

        /**
         * 409 `invalid_transition`, "session is abandoned" (round-2 contract §5): the server cancelled it (a
         * DELETE or discard from this phone, perhaps before a restore). Final: no retry can change it. The
         * package is marked withdrawn and kept on the phone only.
         */
        private suspend fun abandonedOnServer(): SyncOutcome {
            log("$id: the server says it is abandoned; kept on the phone only")
            runCatching { store.markWithdrawn(sid, SessionFileStore.Withdrawal.CANCEL) }
            return keptOnPhone(current())
        }

        /** Sealed or uploading → FAILED with [SessionTrash.KEPT_ON_PHONE]; an open Session waits for its seal. */
        private suspend fun keptOnPhone(status: SessionStatus): SyncOutcome {
            if (status == SessionStatus.SEALED || status == SessionStatus.UPLOADING) {
                repo.transition(id, setOf(SessionStatus.SEALED, SessionStatus.UPLOADING), SessionStatus.FAILED, SessionPatch(lastError = SessionTrash.KEPT_ON_PHONE))
                return SyncOutcome.Failed(SessionTrash.KEPT_ON_PHONE)
            }
            return SyncOutcome.Done
        }

        /**
         * Permanent failure. A sealed Session moves to FAILED; an open one can't (capture owns RECORDING),
         * so the error is recorded and the run after the seal fails it.
         */
        private suspend fun fail(status: SessionStatus, reason: String, bug: Boolean): SyncOutcome {
            val text = (if (bug) "bug: " else "") + reason
            log("$id failed: $text")
            if (status == SessionStatus.SEALED || status == SessionStatus.UPLOADING) {
                repo.transition(id, setOf(SessionStatus.SEALED, SessionStatus.UPLOADING), SessionStatus.FAILED, SessionPatch(lastError = text.take(500)))
            } else {
                repo.recordAttempt(id, text)
            }
            return SyncOutcome.Failed(text)
        }

        private suspend fun <T> call(block: () -> T): T = runInterruptible(Dispatchers.IO) { block() }
    }


    /** Sealed → committed (07 §7 queue lag). A row sealed before T5.18 has no seal time: nothing to measure. */
    private suspend fun queueLag(id: String, committedUtcMs: Long) {
        val row = repo.get(id) ?: return
        val sealed = row.sealedUtcMs ?: return
        runCatching {
            metrics.record(PhoneMetric.UPLOAD_QUEUE_LAG, (committedUtcMs - sealed).toDouble(), mapOf(MetricAttr.URGENT to row.urgentHint))
        }.onFailure { log("$id: recording the queue lag failed: $it") }
    }
    companion object {
        const val DEFAULT_EVENTS_PART_BYTES = 1 shl 20
        private const val SIGNATURE_INVALID = "manifest_signature_invalid"
        private const val CHUNK_DIGEST_MISMATCH = "chunk_digest_mismatch"
        const val MISSING_PARTS_RETRY_MS = 30_000L
        /** After a receipt that doesn't verify: long enough not to hammer, short enough to notice a fix. */
        const val RECEIPT_RETRY_MS = 15 * 60_000L
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_NAME = "audio/%04d.flac"
        /** `session_file` names for what the server holds (T2.6). */
        const val EVENTS_PART_NAME = "events.part%04d"
        const val TRAIL_NAME = "trail.batch"
        /** An urgent Session's lead-in trail batch, sent (or refused) once. */
        const val LEAD_IN_NAME = "trail.lead_in"
        /** The draft transcript on the server (T5.17). */
        const val DRAFT_NAME = "draft.json"
        /** The last partial copy of an urgent Session's events on the server (T3.6). */
        const val PARTIAL_EVENTS_NAME = "events.partial"

        fun sha256Hex(b: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        /** Splits NDJSON at line ends into parts of at most [max] bytes (a longer single line gets its own part). */
        fun splitLines(bytes: ByteArray, max: Int): List<ByteArray> {
            val parts = ArrayList<ByteArray>()
            var partStart = 0
            var lineStart = 0
            fun close(end: Int) {
                parts += bytes.copyOfRange(partStart, end)
                partStart = end
            }
            for (i in bytes.indices) {
                if (bytes[i] != '\n'.code.toByte()) continue
                val lineEnd = i + 1
                if (lineEnd - partStart > max && lineStart > partStart) close(lineStart)
                lineStart = lineEnd
            }
            if (bytes.size - partStart > max && lineStart in (partStart + 1) until bytes.size) close(lineStart)
            if (partStart < bytes.size) close(bytes.size)
            return parts
        }

        /** The 409 every upload call gets once the server cancelled the Session (contract §5). */
        fun abandoned(p: fieldvoice.sync.api.Problem?): Boolean =
            p?.code == "invalid_transition" && p.detail?.contains("abandoned", ignoreCase = true) == true

        private fun describe(f: ApiFailure): String = when (f) {
            is ApiFailure.Http -> "${f.status} ${f.problem?.code ?: ""}".trim()
            is ApiFailure.Network -> "network: ${f.cause.javaClass.simpleName} ${f.cause.message ?: ""}".trim()
            is ApiFailure.BadResponse -> "bad response ${f.status}"
            is ApiFailure.AuthRequired -> "401 after refresh"
            ApiFailure.NoCredential -> "no upload credential"
        }
    }
}
