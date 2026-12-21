package fieldvoice.sync.api

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.TrailPoint
import kotlinx.serialization.KSerializer
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The operations the **upload-only** credential may call (12 R5, R6): push a Session package and the
 * location trail. It holds only that token slot, so the uploader running beside the mic code can't read.
 * Every method is blocking.
 *
 * @param baseUrl the API root, e.g. `https://host/api/v1/`.
 */
class UploadClient(baseUrl: HttpUrl, http: OkHttpClient, uploadToken: TokenSource) {
    private val core = HttpCore(baseUrl, http, uploadToken)

    /**
     * Opens the session when it starts, so chunks can upload while it records (hazard fast path).
     * 201 created or 200 already there. 409 `session_conflict` comes back as [ApiFailure.Http].
     * The sealed manifest goes with [finalizeSession].
     */
    @ApiOperation("putSession")
    fun putSession(open: SessionOpen): ApiResult<ServerSession> = core.exchange(
        { url(core.url("sessions", open.sessionId)).put(core.json(open, SessionOpen.serializer())) },
        { it },
        { ApiResult.Ok(core.decode(it, ServerSession.serializer()), it.code) },
    )

    /**
     * One chunk. Sends `Repr-Digest` over [body] and the session-clock offset and duration. [body] is the
     * FLAC stream, or for a hardened Session ([encrypted], T5.8) the FVE1 file as stored, which the server
     * decrypts and checks against the manifest's plaintext digest before it issues a receipt.
     */
    @ApiOperation("putChunk")
    fun putChunk(
        sid: String, seq: Int, body: ByteArray, offsetMs: Long, durationMs: Long, encrypted: Boolean = false,
    ): UploadResult<ChunkReceipt> =
        upload(ChunkReceipt.serializer()) {
            url(core.url("sessions", sid, "chunks", seq.toString()))
                .header("Repr-Digest", reprDigest(body))
                .header("X-Chunk-Offset-Ms", offsetMs.toString())
                .header("X-Chunk-Duration-Ms", durationMs.toString())
                .put(body.toRequestBody(if (encrypted) FVE1 else FLAC))
        }

    /** Resume check: is chunk [seq] already stored? */
    @ApiOperation("headChunk")
    fun headChunk(sid: String, seq: Int): HeadChunkResult = core.exchange(
        { url(core.url("sessions", sid, "chunks", seq.toString())).head() },
        { if (it is ApiFailure.Http && it.status == 404) HeadChunkResult.Absent else it },
        { HeadChunkResult.Present(it.header("Repr-Digest")) },
    )

    /** One part of `events.jsonl`, already serialised as NDJSON. */
    @ApiOperation("putEvents")
    fun putEvents(sid: String, part: Int, ndjson: ByteArray): UploadResult<PartReceipt> =
        upload(PartReceipt.serializer()) {
            url(core.url("sessions", sid, "events", part.toString()))
                .header("Repr-Digest", reprDigest(ndjson))
                .put(ndjson.toRequestBody(NDJSON))
        }

    /**
     * An urgent Session's `events.jsonl` so far, while it records (T3.6, hazard fast path). Replaces the
     * server's last copy; not one of the numbered parts. 409 once the Session is finalized.
     */
    @ApiOperation("putPartialEvents")
    fun putPartialEvents(sid: String, ndjson: ByteArray): ApiResult<PartialEventsReceipt> = core.exchange(
        {
            url(core.url("sessions", sid, "partial-events"))
                .header("Repr-Digest", reprDigest(ndjson))
                .put(ndjson.toRequestBody(NDJSON))
        },
        { it },
        { ApiResult.Ok(core.decode(it, PartialEventsReceipt.serializer()), it.code) },
    )

    /**
     * The on-device draft transcript, `draft.json` (T5.17), exactly the bytes the sealed manifest lists in
     * `files.draft`. Optional: the server never waits for it. 409 if the manifest lists another one.
     */
    @ApiOperation("putDraft")
    fun putDraft(sid: String, draftJson: ByteArray): UploadResult<DraftReceipt> =
        upload(DraftReceipt.serializer()) {
            url(core.url("sessions", sid, "draft"))
                .header("Repr-Digest", reprDigest(draftJson))
                .put(draftJson.toRequestBody(JSON))
        }

    /**
     * Sends the sealed manifest. 200 complete (with the unsigned receipt) or 202 with `missing` parts.
     * Idempotent for the same manifest; 409 if it disagrees with the open body or a stored chunk.
     */
    @ApiOperation("finalizeSession")
    fun finalizeSession(sid: String, request: FinalizeRequest): ApiResult<FinalizeResponse> = core.exchange(
        { url(core.url("sessions", sid, "finalize")).post(core.json(request, FinalizeRequest.serializer())) },
        { it },
        { ApiResult.Ok(core.decode(it, FinalizeResponse.serializer()), it.code) },
    )

    /**
     * A photo (plan 3.4, T6.10): [image] with its manifest in `Photo-Manifest` (base64url of the JCS bytes) and
     * the device key's detached JWS in `Photo-Signature`. 201 stored, 200 the same photo again (a retry);
     * 409 `photo_exists` and the 422s (signature, links, mismatch) come back as [ApiFailure.Http].
     */
    @ApiOperation("putPhoto")
    fun putPhoto(photoId: String, image: ByteArray, contentType: String, manifestHeader: String, signature: String): ApiResult<StoredPhoto> =
        core.exchange(
            {
                url(core.url("photos", photoId))
                    .header("Photo-Manifest", manifestHeader)
                    .header("Photo-Signature", signature)
                    .put(image.toRequestBody(contentType.toMediaType()))
            },
            { it },
            { ApiResult.Ok(core.decode(it, StoredPhoto.serializer()), it.code) },
        )

    /** A batch of trail points as NDJSON; the server dedupes points, so re-sending a batch is safe. */
    @ApiOperation("putTrailBatch")
    fun putTrailBatch(deviceId: String, batchId: String, points: List<TrailPoint>): UploadResult<TrailReceipt> {
        val body = points.joinToString("") { FieldVoiceJson.encodeToString(TrailPoint.serializer(), it) + "\n" }.toByteArray()
        return upload(TrailReceipt.serializer()) {
            url(core.url("devices", deviceId, "trail", batchId))
                .header("Repr-Digest", reprDigest(body))
                .put(body.toRequestBody(NDJSON))
        }
    }

    /**
     * A batch of the phone's metrics as OTLP/JSON (T5.18, phone-metrics.schema.json). 202 with the point
     * count; 422 if the API refuses its shape, 503 while the collector is down.
     */
    @ApiOperation("postMetrics")
    fun postMetrics(otlpJson: String): ApiResult<MetricsReceipt> = core.exchange(
        { url(core.url("telemetry", "metrics")).post(otlpJson.toRequestBody(JSON)) },
        { it },
        { ApiResult.Ok(core.decode(it, MetricsReceipt.serializer()), it.code) },
    )

    /**
     * Cancels a Session the worker discarded ("cancel recording", Trash) after parts of it may have gone
     * up (red team). 200 `cancelled`: it was still receiving; the server deleted what it stored and marked
     * it abandoned (repeats are 200 too). 404: the server never saw it, nothing to delete. 409 (problem
     * `invalid_transition`): already finalized or processed, too late to cancel. All three are answers,
     * not failures; anything else comes back as an [ApiFailure].
     */
    @ApiOperation("cancelSession")
    fun cancelSession(sid: String): ApiResult<CancelOutcome> = core.exchange(
        { url(core.url("sessions", sid)).delete() },
        {
            when {
                it is ApiFailure.Http && it.status == 404 -> ApiResult.Ok(CancelOutcome.NotOnServer, 404)
                it is ApiFailure.Http && it.status == 409 -> ApiResult.Ok(CancelOutcome.TooLate(it.problem?.code), 409)
                else -> it
            }
        },
        { ApiResult.Ok(CancelOutcome.Cancelled, it.code) },
    )

    /**
     * Discards a **sealed** Session the worker trashed (red team, round-2 contract §3) with its manifest and
     * the JWS made at the seal. 200 `discarded` (repeats too): the server records the seal seq as discarded
     * and, if it had opened the Session, cancels it like [cancelSession]. 404: the manifest's device isn't
     * the caller's live device. 409 `invalid_transition`: already finalized, or urgent. All three are answers;
     * 422 (signature or manifest refused) and the rest come back as an [ApiFailure].
     */
    @ApiOperation("discardSession")
    fun discardSession(sid: String, request: DiscardRequest): ApiResult<DiscardOutcome> = core.exchange(
        { url(core.url("sessions", sid, "discard")).post(core.json(request, DiscardRequest.serializer())) },
        {
            when {
                it is ApiFailure.Http && it.status == 404 -> ApiResult.Ok(DiscardOutcome.NotOnServer, 404)
                it is ApiFailure.Http && it.status == 409 -> ApiResult.Ok(DiscardOutcome.TooLate(it.problem?.code), 409)
                else -> it
            }
        },
        { ApiResult.Ok(DiscardOutcome.Discarded, it.code) },
    )

    private fun <R> upload(serializer: KSerializer<R>, build: Request.Builder.() -> Unit): UploadResult<R> =
        core.exchange(
            build,
            { if (it is ApiFailure.Http && it.status == 409) UploadResult.Conflict(it.problem) else it },
            { r ->
                val receipt = core.decode(r, serializer)
                when (r.code) {
                    200 -> UploadResult.Duplicate(receipt)
                    else -> UploadResult.Stored(receipt)
                }
            },
        )
}
