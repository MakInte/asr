package fieldvoice.sync.api

import fieldvoice.core.assessment.Catalogue
import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.SessionTranscript
import fieldvoice.core.model.review.SubmitRequest
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStream
import java.time.Duration

/**
 * Operations that need the user's **read** token (12 R5). Never hand this client to code in the
 * capture process. Every method is blocking.
 *
 * @param baseUrl the API root, e.g. `https://host/api/v1/`.
 */
class ReadClient(baseUrl: HttpUrl, http: OkHttpClient, readToken: TokenSource) {
    private val core = HttpCore(baseUrl, http, readToken)

    /** The event stream's own client: the server sends a heartbeat every 30 s, so a read may wait that long and more. */
    private val streamCore = HttpCore(
        baseUrl,
        http.newBuilder().readTimeout(STREAM_READ_TIMEOUT).callTimeout(Duration.ZERO).build(),
        readToken,
    )

    /**
     * Opens the device event stream (plan 0.4; replaces FCM) and hands [onEvent] each message until the server
     * ends the stream, the body ends, or [onEvent] returns false. [lastEventId] resumes after an event this
     * stream sent. Messages carry no ids, names or text: `{"t":"sync","type":...}`; the client fetches over the
     * API. [started] gets the call so another thread can cancel it (which ends this with [ApiFailure.Network]).
     */
    @ApiOperation("streamDeviceEvents")
    fun streamDeviceEvents(
        lastEventId: String?,
        started: (Call) -> Unit = {},
        onEvent: (SseEvent) -> Boolean,
    ): ApiResult<StreamClosed> = streamCore.exchange(
        {
            url(streamCore.url("events", "device")).get()
            header("Accept", "text/event-stream")
            header("Cache-Control", "no-cache")
            lastEventId?.takeIf { it.isNotBlank() }?.let { header("Last-Event-ID", it) }
        },
        { it },
        { r ->
            val type = r.body.contentType()
            if (type == null || type.type != "text" || type.subtype != "event-stream") {
                throw IllegalArgumentException("not an event stream: $type")
            }
            val reader = SseReader(r.body.source())
            var stopped = false
            while (true) {
                val e = reader.next() ?: break
                if (!onEvent(e)) {
                    stopped = true
                    break
                }
            }
            ApiResult.Ok(StreamClosed(stopped, reader.retryMs), r.code)
        },
        started = started,
    )

    /** The effective settings, signed with the org's receipt key (plan 0.6); verify before use. */
    @ApiOperation("getConfig")
    fun getConfig(): ApiResult<EffectiveConfig> = core.exchange(
        { url(core.url("config")).get() },
        { it },
        { ApiResult.Ok(core.decode(it, EffectiveConfig.serializer()), it.code) },
    )

    /**
     * Where the scouter stands (Rscribe T7.12): on every change and every minute during a shift. 404 for a device
     * that isn't the caller's; 429 (`Retry-After`) past 30 a minute; 422 `at_in_future` for a clock far ahead.
     */
    @ApiOperation("putScouterState")
    fun putScouterState(deviceId: String, report: ScouterStateReport): ApiResult<ScouterState> = core.exchange(
        { url(core.url("devices", deviceId, "state")).put(core.json(report, ScouterStateReport.serializer())) },
        { it },
        { ApiResult.Ok(core.decode(it, ScouterState.serializer()), it.code) },
    )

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

    /**
     * The machine transcript waiting for the scouter's check (Rscribe T7.6). 409 `not_transcribed` until
     * speech recognition has run.
     */
    @ApiOperation("getSessionTranscript")
    fun getSessionTranscript(sid: String): ApiResult<SessionTranscript> = core.exchange(
        { url(core.url("sessions", sid, "transcript")).get() },
        { it },
        { ApiResult.Ok(core.decode(it, SessionTranscript.serializer()), it.code) },
    )

    /**
     * The scouter's check (T7.6): 202 with the updated view. A replay with the same key and body is 202
     * again (`Idempotent-Replayed`). 409 `already_verified` / `verify_timed_out` / `not_awaiting_verify`
     * when the server no longer waits; 422 `verified_text_mismatch` or `unknown_photo` for a check it can't take.
     */
    @ApiOperation("submitSession")
    fun submitSession(sid: String, request: SubmitRequest, idempotencyKey: String): ApiResult<SessionTranscript> = core.exchange(
        {
            url(core.url("sessions", sid, "submit")).post(core.json(request, SubmitRequest.serializer()))
            header("Idempotency-Key", idempotencyKey)
        },
        { it },
        { ApiResult.Ok(core.decode(it, SessionTranscript.serializer()), it.code) },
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

    /**
     * The asset register inside a box (T8.1's picker). [bbox] is min_lon,min_lat,max_lon,max_lat; retired assets are
     * left out. One page of at most [limit]; the picker asks for a small box, so it does not follow `next`.
     */
    @ApiOperation("listAssets")
    fun listAssets(
        minLon: Double, minLat: Double, maxLon: Double, maxLat: Double,
        type: String? = null, limit: Int? = null, after: String? = null,
    ): ApiResult<AssetPage> = core.exchange(
        {
            val u = core.url("assets").newBuilder().addQueryParameter("bbox", "$minLon,$minLat,$maxLon,$maxLat")
            type?.let { u.addQueryParameter("type", it) }
            limit?.let { u.addQueryParameter("limit", it.toString()) }
            after?.let { u.addQueryParameter("after", it) }
            url(u.build()).get()
        },
        { it },
        { ApiResult.Ok(core.decode(it, AssetPage.serializer()), it.code) },
    )

    /**
     * Dispatch messages to this scouter (Rscribe T7.17), oldest first: those after the message [after], else the
     * last 24 hours. Expired ones are left out. Only the device's own user; another's device is 404.
     */
    @ApiOperation("listDeviceMessages")
    fun listDeviceMessages(deviceId: String, after: String? = null, limit: Int? = null): ApiResult<InboxPage> = core.exchange(
        {
            val u = core.url("devices", deviceId, "messages").newBuilder()
            after?.let { u.addQueryParameter("after", it) }
            limit?.let { u.addQueryParameter("limit", it.toString()) }
            url(u.build()).get()
        },
        { it },
        { ApiResult.Ok(core.decode(it, InboxPage.serializer()), it.code) },
    )

    /**
     * Notes that a message reached the phone, was said, or was acknowledged (with an optional reply). Safe to repeat:
     * each step is kept once. 404 when this scouter isn't a recipient; 409 `already_replied` for a second reply.
     */
    @ApiOperation("postMessageReceipt")
    fun postMessageReceipt(messageId: String, request: MessageReceiptPost): ApiResult<MessageReceiptResult> = core.exchange(
        { url(core.url("messages", messageId, "receipts")).post(core.json(request, MessageReceiptPost.serializer())) },
        { it },
        { ApiResult.Ok(core.decode(it, MessageReceiptResult.serializer()), it.code) },
    )

    /** Reports a roadblock or flooding (T6.15); the server tells the crews near it. Retried with the same [idempotencyKey]. */
    @ApiOperation("createCrewAlert")
    fun createCrewAlert(request: CrewAlertCreate, idempotencyKey: String? = null): ApiResult<CrewAlert> = core.exchange(
        {
            url(core.url("crew-alerts")).post(core.json(request, CrewAlertCreate.serializer()))
            idempotencyKey?.let { header("Idempotency-Key", it) }
        },
        { it },
        { ApiResult.Ok(core.decode(it, CrewAlert.serializer()), it.code, it.header("ETag")) },
    )

    /** Active crew alerts near a point, nearest first (the org's alert radius, 10 miles by default). */
    @ApiOperation("listCrewAlerts")
    fun listCrewAlerts(lat: Double, lon: Double): ApiResult<CrewAlertList> = core.exchange(
        {
            val u = core.url("crew-alerts").newBuilder()
                .addQueryParameter("lat", lat.toString()).addQueryParameter("lon", lon.toString())
            url(u.build()).get()
        },
        { it },
        { ApiResult.Ok(core.decode(it, CrewAlertList.serializer()), it.code) },
    )

    /** "Road's open": clears an alert. 409 `already_cleared` (with `Problem.alert`) or `expired` when it is gone. */
    @ApiOperation("clearCrewAlert")
    fun clearCrewAlert(aid: String, request: CrewAlertClear = CrewAlertClear()): ApiResult<CrewAlert> = core.exchange(
        { url(core.url("crew-alerts", aid, "clearance")).post(core.json(request, CrewAlertClear.serializer())) },
        { it },
        { ApiResult.Ok(core.decode(it, CrewAlert.serializer()), it.code, it.header("ETag")) },
    )

    /** The worker's crew's work orders, most urgent first (T6.19). Someone in no crew gets none. */
    @ApiOperation("listWorkOrders")
    fun listWorkOrders(): ApiResult<WorkOrderList> = core.exchange(
        { url(core.url("work-orders")).get() },
        { it },
        { ApiResult.Ok(core.decode(it, WorkOrderList.serializer()), it.code) },
    )

    /** Sets or clears the ETR, or moves the work order. A stale [ifMatch] is 412; a refused change 403 or 409. */
    @ApiOperation("updateWorkOrder")
    fun updateWorkOrder(woId: String, ifMatch: String, request: WorkOrderPatch): ApiResult<WorkOrder> = core.exchange(
        {
            url(core.url("work-orders", woId)).patch(core.json(request, WorkOrderPatch.serializer()))
            header("If-Match", ifMatch)
        },
        { it },
        { ApiResult.Ok(core.decode(it, WorkOrder.serializer()), it.code, it.header("ETag")) },
    )

    /**
     * Open faults, critical loads and crew alerts around the day's work (T6.35): the crew's open work orders,
     * and [lat]/[lon] when given. With neither the server answers 422 `no_work_area`.
     */
    @ApiOperation("getBriefing")
    fun getBriefing(lat: Double? = null, lon: Double? = null): ApiResult<Briefing> = core.exchange(
        {
            val u = core.url("briefing").newBuilder()
            if (lat != null && lon != null) u.addQueryParameter("lat", lat.toString()).addQueryParameter("lon", lon.toString())
            url(u.build()).get()
        },
        { it },
        { ApiResult.Ok(core.decode(it, Briefing.serializer()), it.code) },
    )

    /** Unauthenticated (T6.35): a visiting worker redeems a mutual-aid code before they have an account. */
    @ApiOperation("enrolGuest")
    fun enrolGuest(request: GuestEnrolmentRequest): ApiResult<GuestAccount> = core.exchange(
        { url(core.url("mutual-aid", "enrolments")).post(core.json(request, GuestEnrolmentRequest.serializer())) },
        { it },
        { ApiResult.Ok(core.decode(it, GuestAccount.serializer()), it.code) },
        authenticated = false,
    )

    /**
     * The guides this worker should keep offline (T6.18). With [ifNoneMatch] equal to the server's etag the
     * answer is `Ok(null, 304)`: nothing changed.
     */
    @ApiOperation("getGuideManifest")
    fun getGuideManifest(ifNoneMatch: String? = null): ApiResult<GuideManifest?> = core.exchange(
        {
            url(core.url("guides", "manifest")).get()
            ifNoneMatch?.let { header("If-None-Match", it) }
        },
        { f -> if (f is ApiFailure.Http && f.status == 304) ApiResult.Ok(null, 304) else f },
        { ApiResult.Ok(core.decode(it, GuideManifest.serializer()), it.code, it.header("ETag")) },
    )

    /**
     * The org's lists, materials and newest templates, kept on the phone (T8.2). With [ifNoneMatch] equal to the
     * last etag the answer is `Ok(null, 304)`: nothing changed.
     */
    @ApiOperation("getCatalogue")
    fun getCatalogue(ifNoneMatch: String? = null): ApiResult<Catalogue?> = core.exchange(
        {
            url(core.url("setup", "catalogue")).get()
            ifNoneMatch?.let { header("If-None-Match", it) }
        },
        { f -> if (f is ApiFailure.Http && f.status == 304) ApiResult.Ok(null, 304) else f },
        { ApiResult.Ok(core.decode(it, Catalogue.serializer()), it.code, it.header("ETag")) },
    )

    /**
     * Streams one version of a guide's file to [sink] (up to 100 MB, so never held in memory). The caller
     * checks its hash. Built from the id and version, never from the manifest's `href`.
     */
    @ApiOperation("getGuideContent")
    fun getGuideContent(guideId: String, version: Int, sink: (InputStream) -> Unit): ApiResult<Unit> = core.exchange(
        { url(core.url("guides", guideId, "versions", version.toString(), "content")).get() },
        { it },
        { r -> r.body.byteStream().use(sink); ApiResult.Ok(Unit, r.code) },
    )

    /**
     * The newest phone build on the appliance (Rscribe T8.11): `Ok(null, 404)` when it holds none. The phone
     * offers it only when its version code is above the phone's own.
     */
    @ApiOperation("getAppRelease")
    fun getAppRelease(): ApiResult<AppRelease?> = core.exchange(
        { url(core.url("app", "release")).get() },
        { f -> if (f is ApiFailure.Http && f.status == 404) ApiResult.Ok(null, 404) else f },
        { ApiResult.Ok(core.decode(it, AppRelease.serializer()), it.code) },
    )

    /**
     * Streams that build's APK to [sink], from byte [from] on (a `Range` request, to resume). [sink] gets the
     * body and whether the server answered with the range (206) or the whole file (200). The caller checks the
     * size and SHA-256 against [getAppRelease].
     */
    @ApiOperation("getAppReleaseApk")
    fun getAppReleaseApk(from: Long = 0, sink: (InputStream, partial: Boolean) -> Unit): ApiResult<Unit> = core.exchange(
        {
            url(core.url("app", "release.apk")).get()
            if (from > 0) header("Range", "bytes=$from-")
        },
        { it },
        { r -> r.body.byteStream().use { sink(it, r.code == 206) }; ApiResult.Ok(Unit, r.code) },
    )

    /** Which tile layers the caller may use and whether a basemap is installed (with its size). */
    @ApiOperation("listTileLayers")
    fun listTileLayers(): ApiResult<TileLayers> = core.exchange(
        { url(core.url("tiles")).get() },
        { it },
        { ApiResult.Ok(core.decode(it, TileLayers.serializer()), it.code) },
    )

    /**
     * Streams the basemap archive (up to gigabytes, never held in memory) to [sink]. [ifNoneMatch]: the ETag of
     * the copy held, so an unchanged archive is `Ok(null, 304)`. [resumeFrom] > 0 with [ifRange]: continue a
     * broken download; the server sends the rest (206, `append`) or, if the archive changed, all of it (200).
     * [sink] gets the answer's ETag before the bytes, so a broken download knows what it holds.
     * No call timeout: a large archive takes a while on slow Wi-Fi; a stalled read still fails.
     */
    @ApiOperation("getBasemap")
    fun getBasemap(
        ifNoneMatch: String? = null,
        resumeFrom: Long = 0,
        ifRange: String? = null,
        sink: (InputStream, BasemapBody) -> Unit,
    ): ApiResult<BasemapBody?> = streamCore.exchange(
        {
            url(streamCore.url("basemap.pmtiles")).get()
            ifNoneMatch?.let { header("If-None-Match", it) }
            if (resumeFrom > 0 && ifRange != null) {
                header("Range", "bytes=$resumeFrom-")
                header("If-Range", ifRange)
            }
        },
        { f -> if (f is ApiFailure.Http && f.status == 304) ApiResult.Ok(null, 304) else f },
        { r ->
            val body = BasemapBody(r.header("ETag"), append = r.code == 206)
            r.body.byteStream().use { sink(it, body) }
            ApiResult.Ok(body, r.code)
        },
    )

    /** Patrol zones; [mine]: only those of the crews the caller is on now. */
    @ApiOperation("listPatrolZones")
    fun listPatrolZones(mine: Boolean = false): ApiResult<PatrolZoneList> = core.exchange(
        {
            val u = core.url("patrol-zones").newBuilder()
            if (mine) u.addQueryParameter("mine", "true")
            url(u.build()).get()
        },
        { it },
        { ApiResult.Ok(core.decode(it, PatrolZoneList.serializer()), it.code) },
    )

    private fun Request.Builder.versioned(ifMatch: String, idempotencyKey: String?) {
        header("If-Match", ifMatch)
        idempotencyKey?.let { header("Idempotency-Key", it) }
    }
}

/** How a device event stream closed: [stopped] when the handler asked; [retryMs] the server's last `retry`. */
data class StreamClosed(val stopped: Boolean, val retryMs: Long?)

/** Three missed heartbeats (30 s each) before a silent connection counts as dead. */
val STREAM_READ_TIMEOUT: Duration = Duration.ofSeconds(95)

/** The ETag the server sends for report [version]. */
fun reportEtag(version: Int): String = "\"$version\""
