package fieldvoice.sync.api

import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewBundle
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Operations that need the user's **read** token (12 R5). Never hand this client to code in the
 * capture process. Every method is blocking.
 *
 * @param baseUrl the API root, e.g. `https://host/api/v1/`.
 */
class ReadClient(baseUrl: HttpUrl, http: OkHttpClient, readToken: TokenSource) {
    private val core = HttpCore(baseUrl, http, readToken)

    @ApiOperation("getSession")
    fun getSession(sid: String): ApiResult<ServerSession> = core.exchange(
        { url(core.url("sessions", sid)).get() },
        { it },
        { ApiResult.Ok(core.decode(it, ServerSession.serializer()), it.code) },
    )

    /** The review bundle. Until `session.state` is `processed`, poll again after `session.poll_after_s`. */
    @ApiOperation("getSessionResult")
    fun getSessionResult(sid: String): ApiResult<ReviewBundle> = core.exchange(
        { url(core.url("sessions", sid, "result")).get() },
        { it },
        { ApiResult.Ok(core.decode(it, ReviewBundle.serializer()), it.code) },
    )

    /** Unauthenticated (T5.3): fetched before the device key exists, so before sign-in. */
    @ApiOperation("getAttestationChallenge")
    fun attestationChallenge(): ApiResult<AttestationChallenge> = core.exchange(
        { url(core.url("devices", "attestation-challenge")).get() },
        { it },
        { ApiResult.Ok(core.decode(it, AttestationChallenge.serializer()), it.code) },
        authenticated = false,
    )

    @ApiOperation("registerDevice")
    fun registerDevice(registration: DeviceRegistration, idempotencyKey: String? = null): ApiResult<Device> = core.exchange(
        {
            url(core.url("devices")).post(core.json(registration, DeviceRegistration.serializer()))
            idempotencyKey?.let { header("Idempotency-Key", it) }
        },
        { it },
        { ApiResult.Ok(core.decode(it, Device.serializer()), it.code) },
    )

    @ApiOperation("putPushToken")
    fun putPushToken(deviceId: String, fcmToken: String): ApiResult<Unit> = core.exchange(
        { url(core.url("devices", deviceId, "push-token")).put(core.json(PushTokenRequest(fcmToken), PushTokenRequest.serializer())) },
        { it },
        { ApiResult.Ok(Unit, it.code) },
    )

    /** [ifMatch] is the report's ETag (`"<version>"`). A stale one returns 412 `version_conflict`. */
    @ApiOperation("confirmReport")
    fun confirmReport(rid: String, ifMatch: String, request: ConfirmationRequest, idempotencyKey: String? = null): ApiResult<Report> =
        core.exchange(
            {
                url(core.url("reports", rid, "confirmations")).post(core.json(request, ConfirmationRequest.serializer()))
                versioned(ifMatch, idempotencyKey)
            },
            { it },
            { ApiResult.Ok(core.decode(it, Report.serializer()), it.code, it.header("ETag")) },
        )

    @ApiOperation("reviseReport")
    fun reviseReport(rid: String, ifMatch: String, request: RevisionRequest, idempotencyKey: String? = null): ApiResult<RevisionAccepted> =
        core.exchange(
            {
                url(core.url("reports", rid, "revisions")).post(core.json(request, RevisionRequest.serializer()))
                versioned(ifMatch, idempotencyKey)
            },
            { it },
            { ApiResult.Ok(core.decode(it, RevisionAccepted.serializer()), it.code, it.header("ETag")) },
        )

    /** "Report a problem" (T6.21): 201 with the stored ticket; 422 if the API refuses its shape. */
    @ApiOperation("postSupportTicket")
    fun postSupportTicket(request: SupportTicketRequest): ApiResult<SupportTicket> = core.exchange(
        { url(core.url("support", "tickets")).post(core.json(request, SupportTicketRequest.serializer())) },
        { it },
        { ApiResult.Ok(core.decode(it, SupportTicket.serializer()), it.code) },
    )

    /** The worker's own tickets, newest first, with status and support's replies (T6.21). */
    @ApiOperation("listSupportTickets")
    fun listSupportTickets(): ApiResult<SupportTicketList> = core.exchange(
        { url(core.url("support", "tickets")).get() },
        { it },
        { ApiResult.Ok(core.decode(it, SupportTicketList.serializer()), it.code) },
    )

    /**
     * Files a fault (T6.6). 201 with the fault; 409 `possible_duplicate` carries `Problem.existing` (T6.37),
     * after which the worker either opens that one or files again with `confirmNew`.
     */
    @ApiOperation("createHazardFlag")
    fun createHazardFlag(request: HazardFlagCreate, idempotencyKey: String? = null): ApiResult<HazardFlag> = core.exchange(
        {
            url(core.url("hazard-flags")).post(core.json(request, HazardFlagCreate.serializer()))
            idempotencyKey?.let { header("Idempotency-Key", it) }
        },
        { it },
        { ApiResult.Ok(core.decode(it, HazardFlag.serializer()), it.code, it.header("ETag")) },
    )

    /** Faults within [radiusM] of a point, nearest first (T6.12; the server's default is 5 miles). */
    @ApiOperation("listHazardFlags")
    fun listHazardFlags(lat: Double, lon: Double, radiusM: Double? = null, includeClosed: Boolean = false): ApiResult<HazardFlagList> =
        core.exchange(
            {
                val u = core.url("hazard-flags").newBuilder()
                    .addQueryParameter("lat", lat.toString()).addQueryParameter("lon", lon.toString())
                radiusM?.let { u.addQueryParameter("radius_m", it.toString()) }
                if (includeClosed) u.addQueryParameter("include_closed", "true")
                url(u.build()).get()
            },
            { it },
            { ApiResult.Ok(core.decode(it, HazardFlagList.serializer()), it.code) },
        )

    @ApiOperation("getHazardFlag")
    fun getHazardFlag(fid: String): ApiResult<HazardFlag> = core.exchange(
        { url(core.url("hazard-flags", fid)).get() },
        { it },
        { ApiResult.Ok(core.decode(it, HazardFlag.serializer()), it.code, it.header("ETag")) },
    )

    /** Moves a fault (T6.13). A stale [ifMatch] is 412 with `Problem.flag`; a refused move 409 or 403. */
    @ApiOperation("transitionHazardFlag")
    fun transitionHazardFlag(fid: String, ifMatch: String, request: HazardFlagTransition, idempotencyKey: String? = null): ApiResult<HazardFlag> =
        core.exchange(
            {
                url(core.url("hazard-flags", fid, "transitions")).post(core.json(request, HazardFlagTransition.serializer()))
                versioned(ifMatch, idempotencyKey)
            },
            { it },
            { ApiResult.Ok(core.decode(it, HazardFlag.serializer()), it.code, it.header("ETag")) },
        )

    private fun Request.Builder.versioned(ifMatch: String, idempotencyKey: String?) {
        header("If-Match", ifMatch)
        idempotencyKey?.let { header("Idempotency-Key", it) }
    }
}

/** The ETag the server sends for report [version]. */
fun reportEtag(version: Int): String = "\"$version\""
