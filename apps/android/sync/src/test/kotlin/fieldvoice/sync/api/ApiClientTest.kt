package fieldvoice.sync.api

import fieldvoice.core.assessment.Catalogue
import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.GeoVerdict
import fieldvoice.core.model.review.ProcessingState
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.TrailPoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiClientTest {
    private val schemas = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val exampleSession = schemas.resolve("examples").listFiles()!!.single { it.name.startsWith("session-") }
    private val sid = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"

    private lateinit var server: MockWebServer
    private lateinit var upload: UploadClient
    private lateinit var read: ReadClient
    private val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        upload = UploadClient(server.url("/api/v1/"), http) { "upload-token" }
        read = ReadClient(server.url("/api/v1/"), http) { "read-token" }
    }

    @After fun tearDown() = server.close()

    private fun respond(code: Int, body: String = "", contentType: String = "application/json", vararg headers: Pair<String, String>) =
        server.enqueue(
            MockResponse.Builder().code(code).body(body).addHeader("Content-Type", contentType)
                .apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build(),
        )

    private fun problem(status: Int, code: String) =
        """{"type":"https://errors.fieldvoice.invalid/$code","title":"$code","status":$status,"code":"$code","request_id":"req_1"}"""

    private fun taken(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

    private fun receipt(status: String, seq: Int = 3) = """{"status":"$status","seq":$seq,"sha256":"${"a".repeat(64)}"}"""

    // ---- chunk upload --------------------------------------------------------------------------------

    @Test fun `putChunk sends the RFC 9530 digest, the clock headers and the upload token`() {
        respond(201, receipt("stored"))
        val flac = "fLaC fake chunk bytes".toByteArray()

        val result = upload.putChunk(sid, seq = 3, body = flac, offsetMs = 60_000, durationMs = 30_000)

        assertIs<UploadResult.Stored<ChunkReceipt>>(result)
        assertEquals(3, result.receipt.seq)
        val req = taken()
        assertEquals("PUT", req.method)
        assertEquals("/api/v1/sessions/$sid/chunks/3", req.url.encodedPath)
        val sha = MessageDigest.getInstance("SHA-256").digest(flac)
        assertEquals("sha-256=:${Base64.getEncoder().encodeToString(sha)}:", req.headers["Repr-Digest"])
        assertTrue(Regex("^sha-256=:[A-Za-z0-9+/]{43}=:$").matches(req.headers["Repr-Digest"]!!))
        assertEquals("60000", req.headers["X-Chunk-Offset-Ms"])
        assertEquals("30000", req.headers["X-Chunk-Duration-Ms"])
        assertEquals("audio/flac", req.headers["Content-Type"])
        assertEquals("Bearer upload-token", req.headers["Authorization"])
        assertTrue(flac.contentEquals(req.body!!.toByteArray()))
    }

    @Test fun `reprDigest matches a known vector`() {
        assertEquals("sha-256=:LPJNul+wow4m6DsqxbninhsWHlwfp0JecwQzYpOLmCQ=:", reprDigest("hello".toByteArray()))
    }

    @Test fun `200 is a duplicate, which is durable`() {
        respond(200, receipt("duplicate"))
        val result = upload.putChunk(sid, 3, byteArrayOf(1), 0, 1)
        assertIs<UploadResult.Duplicate<ChunkReceipt>>(result)
        assertEquals(ReceiptStatus.DUPLICATE, result.receipt.status)
        assertTrue(result.isDurable)
    }

    @Test fun `409 is a conflict, not a retryable failure`() {
        respond(409, problem(409, "chunk_digest_mismatch"), "application/problem+json")
        val result = upload.putChunk(sid, 3, byteArrayOf(2), 0, 1)
        assertIs<UploadResult.Conflict>(result)
        assertEquals("chunk_digest_mismatch", result.problem?.code)
        assertEquals("req_1", result.problem?.requestId)
        assertTrue(!result.isDurable)
    }

    @Test fun `422 digest mismatch is a permanent failure, 503 is retryable with Retry-After`() {
        respond(422, problem(422, "digest_mismatch"), "application/problem+json")
        val bad = upload.putChunk(sid, 3, byteArrayOf(3), 0, 1)
        assertIs<ApiFailure.Http>(bad)
        assertEquals("digest_mismatch", bad.problem?.code)
        assertTrue(!bad.retryable)

        respond(503, problem(503, "dependency_unavailable"), "application/problem+json", "Retry-After" to "30")
        val down = upload.putChunk(sid, 3, byteArrayOf(3), 0, 1)
        assertIs<ApiFailure.Http>(down)
        assertTrue(down.retryable)
        assertEquals(30L, down.retryAfterSeconds)
    }

    @Test fun `a Retry-After of a year is cut to 15 minutes, and a date or negative value is ignored`() {
        respond(429, problem(429, "rate_limited"), "application/problem+json", "Retry-After" to "31536000")
        assertEquals(RetryAfter.MAX_SECONDS, assertIs<ApiFailure.Http>(upload.putChunk(sid, 3, byteArrayOf(3), 0, 1)).retryAfterSeconds)
        respond(429, problem(429, "rate_limited"), "application/problem+json", "Retry-After" to "1")
        assertEquals(1L, assertIs<ApiFailure.Http>(upload.putChunk(sid, 3, byteArrayOf(3), 0, 1)).retryAfterSeconds)
        respond(429, problem(429, "rate_limited"), "application/problem+json", "Retry-After" to "-5")
        assertNull(assertIs<ApiFailure.Http>(upload.putChunk(sid, 3, byteArrayOf(3), 0, 1)).retryAfterSeconds)
        respond(503, problem(503, "unavailable"), "application/problem+json", "Retry-After" to "Wed, 21 Oct 2099 07:28:00 GMT")
        assertNull(assertIs<ApiFailure.Http>(upload.putChunk(sid, 3, byteArrayOf(3), 0, 1)).retryAfterSeconds)
    }

    @Test fun `cancelSession sends DELETE with the upload token, and 200, 404 and 409 are all answers`() {
        respond(200, """{"status":"cancelled"}""")
        assertEquals(ApiResult.Ok(CancelOutcome.Cancelled, 200), upload.cancelSession(sid))
        val req = taken()
        assertEquals("DELETE", req.method)
        assertEquals("/api/v1/sessions/$sid", req.url.encodedPath)
        assertEquals("Bearer upload-token", req.headers["Authorization"])

        respond(404, problem(404, "not_found"), "application/problem+json")
        assertEquals(ApiResult.Ok(CancelOutcome.NotOnServer, 404), upload.cancelSession(sid))
        respond(409, problem(409, "invalid_transition"), "application/problem+json")
        assertEquals(ApiResult.Ok(CancelOutcome.TooLate("invalid_transition"), 409), upload.cancelSession(sid))
        respond(503, problem(503, "unavailable"), "application/problem+json")
        assertTrue(assertIs<ApiFailure.Http>(upload.cancelSession(sid)).retryable)
        respond(403, problem(403, "forbidden"), "application/problem+json")
        assertTrue(!assertIs<ApiFailure.Http>(upload.cancelSession(sid)).retryable)
    }

    @Test fun `discardSession posts the manifest and its JWS with the upload token, and 200, 404 and 409 are answers`() {
        val manifestJson = exampleSession.resolve("manifest.json").readText()
        val m = FieldVoiceJson.decodeFromString(SessionManifest.serializer(), manifestJson)
            .copy(seal = SessionManifest.Seal(1, null, 1_765_843_200_000))
        val request = DiscardRequest(m, "aGVhZGVy..c2ln")
        respond(200, """{"status":"discarded"}""")
        assertEquals(ApiResult.Ok(DiscardOutcome.Discarded, 200), upload.discardSession(sid, request))
        val req = taken()
        assertEquals("POST", req.method)
        assertEquals("/api/v1/sessions/$sid/discard", req.url.encodedPath)
        assertEquals("Bearer upload-token", req.headers["Authorization"])
        val sent = Json.parseToJsonElement(req.body!!.utf8()).jsonObject
        assertEquals(setOf("manifest", "manifest_jws"), sent.keys)
        assertEquals("aGVhZGVy..c2ln", sent["manifest_jws"]!!.jsonPrimitive.content)
        assertEquals(1, sent["manifest"]!!.jsonObject["seal"]!!.jsonObject["seq"]!!.jsonPrimitive.content.toInt())

        respond(404, problem(404, "not_found"), "application/problem+json")
        assertEquals(ApiResult.Ok(DiscardOutcome.NotOnServer, 404), upload.discardSession(sid, request))
        respond(409, problem(409, "invalid_transition"), "application/problem+json")
        assertEquals(ApiResult.Ok(DiscardOutcome.TooLate("invalid_transition"), 409), upload.discardSession(sid, request))
        respond(422, problem(422, "manifest_signature_invalid"), "application/problem+json")
        assertEquals("manifest_signature_invalid", assertIs<ApiFailure.Http>(upload.discardSession(sid, request)).problem?.code)
        respond(503, problem(503, "unavailable"), "application/problem+json")
        assertTrue(assertIs<ApiFailure.Http>(upload.discardSession(sid, request)).retryable)
    }

    @Test fun `putPhoto sends the image with its manifest and signature headers, under the upload token`() {
        val image = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val stored = """{"id":"$sid","flag_id":"flt_${"a".repeat(32)}","session_id":null,"kind":"after","layer":"photo",""" +
            """"pair_of":null,"drawing_of":null,"sha256":"${"b".repeat(64)}","size":6,"content_type":"image/jpeg",""" +
            """"taken_at":"2026-12-21T12:00:00+00:00","point":{"type":"Point","coordinates":[-87.6,41.9]},"acc_m":5.0,""" +
            """"device_id":"00000000-0000-4000-8000-000000000001","uploaded_by":"u","trail_check":"match",""" +
            """"trail_distance_m":3.2,"created_at":"2026-12-21T12:00:01+00:00","content_deleted_at":null}"""
        respond(201, stored)
        val ok = assertIs<ApiResult.Ok<StoredPhoto>>(upload.putPhoto(sid, image, "image/jpeg", "eyJ2IjoxfQ", "aGVhZGVy..c2ln"))
        assertEquals(201, ok.status)
        assertEquals("after", ok.value.kind)
        assertEquals("match", ok.value.trailCheck)
        val req = taken()
        assertEquals("PUT", req.method)
        assertEquals("/api/v1/photos/$sid", req.url.encodedPath)
        assertEquals("Bearer upload-token", req.headers["Authorization"])
        assertEquals("eyJ2IjoxfQ", req.headers["Photo-Manifest"])
        assertEquals("aGVhZGVy..c2ln", req.headers["Photo-Signature"])
        assertEquals("image/jpeg", req.headers["Content-Type"])
        assertTrue(image.contentEquals(req.body!!.toByteArray()))

        respond(200, stored, "application/json", "Idempotent-Replayed" to "true")
        assertEquals(200, assertIs<ApiResult.Ok<StoredPhoto>>(upload.putPhoto(sid, image, "image/jpeg", "eyJ2IjoxfQ", "x..y")).status)
        respond(422, problem(422, "manifest_signature_invalid"), "application/problem+json")
        assertEquals("manifest_signature_invalid", assertIs<ApiFailure.Http>(upload.putPhoto(sid, image, "image/jpeg", "e", "x..y")).problem?.code)
    }

    @Test fun `a non-problem error body still gives a typed failure`() {
        respond(502, "<html>bad gateway</html>", "text/html")
        val result = upload.putChunk(sid, 1, byteArrayOf(0), 0, 1)
        assertIs<ApiFailure.Http>(result)
        assertNull(result.problem)
        assertTrue(result.retryable)
    }

    @Test fun `network errors are retryable failures`() {
        server.close()
        val result = upload.putChunk(sid, 1, byteArrayOf(0), 0, 1)
        assertIs<ApiFailure.Network>(result)
        assertTrue(result.retryable)
    }

    @Test fun `an empty token slot sends nothing`() {
        val noToken = UploadClient(server.url("/api/v1/"), http) { null }
        assertEquals(ApiFailure.NoCredential, noToken.putChunk(sid, 1, byteArrayOf(0), 0, 1))
        assertEquals(0, server.requestCount)
    }

    @Test fun `headChunk maps 200 and 404`() {
        respond(200, "", "audio/flac", "Repr-Digest" to "sha-256=:LPJNul+wow4m6DsqxbninhsWHlwfp0JecwQzYpOLmCQ=:")
        val present = upload.headChunk(sid, 1)
        assertIs<HeadChunkResult.Present>(present)
        assertEquals("sha-256=:LPJNul+wow4m6DsqxbninhsWHlwfp0JecwQzYpOLmCQ=:", present.reprDigest)
        assertEquals("HEAD", taken().method)

        respond(404)
        assertEquals(HeadChunkResult.Absent, upload.headChunk(sid, 2))
    }

    // ---- session, events, trail, finalize ------------------------------------------------------------

    @Test fun `putSession sends the start-time open body as written by core-model`() {
        val openJson = exampleSession.resolve("open.json").readText()
        val open = FieldVoiceJson.decodeFromString(SessionOpen.serializer(), openJson)
        respond(201, """{"id":"$sid","state":"receiving","device_id":"dev_7Q2","user_id":"usr_41","urgent":true,"urgent_throttled":false}""")

        val result = upload.putSession(open)

        assertIs<ApiResult.Ok<ServerSession>>(result)
        assertEquals(201, result.status)
        assertEquals(false, result.value.urgentThrottled)
        val req = taken()
        assertEquals("/api/v1/sessions/$sid", req.url.encodedPath)
        assertEquals(Json.parseToJsonElement(openJson), Json.parseToJsonElement(req.body!!.utf8()))
    }

    @Test fun `putEvents and putTrailBatch send NDJSON with a digest`() {
        respond(201, """{"status":"stored","part":1,"sha256":"${"b".repeat(64)}"}""")
        val events = exampleSession.resolve("events.jsonl").readBytes()
        assertIs<UploadResult.Stored<PartReceipt>>(upload.putEvents(sid, 1, events))
        taken().let {
            assertEquals("/api/v1/sessions/$sid/events/1", it.url.encodedPath)
            assertEquals("application/x-ndjson", it.headers["Content-Type"])
            assertEquals(reprDigest(events), it.headers["Repr-Digest"])
        }

        val points = exampleSession.resolve("trail.jsonl").readLines().filter(String::isNotBlank)
            .map { FieldVoiceJson.decodeFromString(TrailPoint.serializer(), it) }
        val batch = "01JF3Z9A0B1C2D3E4F5G6H7J8K"
        respond(200, """{"status":"duplicate","batch_id":"$batch","points":${points.size}}""")
        assertIs<UploadResult.Duplicate<TrailReceipt>>(upload.putTrailBatch("dev_7Q2", batch, points))
        taken().let {
            assertEquals("/api/v1/devices/dev_7Q2/trail/$batch", it.url.encodedPath)
            val lines = it.body!!.utf8().split("\n").filter(String::isNotEmpty)
            assertEquals(points, lines.map { l -> FieldVoiceJson.decodeFromString(TrailPoint.serializer(), l) })
            assertEquals(reprDigest(it.body!!.toByteArray()), it.headers["Repr-Digest"])
        }
    }

    @Test fun `finalize sends the manifest signature and surfaces 202 missing parts and the signed receipt`() {
        val session = """{"id":"$sid","state":"receiving","device_id":"d","user_id":"u","missing":[2]}"""
        respond(202, """{"session":$session,"receipt":null}""")
        val manifestJson = exampleSession.resolve("manifest.json").readText()
        val request = FinalizeRequest(FieldVoiceJson.decodeFromString(SessionManifest.serializer(), manifestJson), manifestJws = "aGVhZGVy..c2ln", eventsParts = 1)
        val partial = upload.finalizeSession(sid, request)
        assertIs<ApiResult.Ok<FinalizeResponse>>(partial)
        assertEquals(202, partial.status)
        assertEquals(listOf(2), partial.value.session.missing)
        assertNull(partial.value.receipt)
        val sent = Json.parseToJsonElement(taken().body!!.utf8()).jsonObject
        assertEquals(setOf("manifest", "manifest_jws", "events_parts"), sent.keys)
        assertEquals("aGVhZGVy..c2ln", sent["manifest_jws"]!!.jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement(manifestJson), sent["manifest"])

        val receipt = """{"session_id":"$sid","chunks":[{"seq":1,"sha256":"${"a".repeat(64)}"}],"manifest_sha256":"${"c".repeat(64)}","stored_at":"2026-12-10T12:00:00Z","jws":"h.p.s","endorsements":["e.f.g"]}"""
        respond(200, """{"session":${session.replace("\"missing\":[2]", "\"missing\":[]")},"receipt":$receipt}""")
        val done = upload.finalizeSession(sid, request)
        assertIs<ApiResult.Ok<FinalizeResponse>>(done)
        assertEquals(200, done.status)
        assertEquals("h.p.s", done.value.receipt!!.jws)
        assertEquals(listOf("e.f.g"), done.value.receipt!!.endorsements)
    }

    // ---- read side ----------------------------------------------------------------------------------

    @Test fun `getSessionResult decodes the review-bundle fixtures`() {
        val fixtures = schemas.resolve("fixtures/review-bundle").listFiles()!!.filter { it.extension == "json" }.sorted()
        assertTrue(fixtures.isNotEmpty())
        for (fixture in fixtures) {
            respond(200, fixture.readText())
            val result = read.getSessionResult(sid)
            assertIs<ApiResult.Ok<ReviewBundle>>(result, fixture.name)
            assertEquals(
                FieldVoiceJson.decodeFromString(ReviewBundle.serializer(), fixture.readText()),
                result.value,
            )
            val req = taken()
            assertEquals("/api/v1/sessions/$sid/result", req.url.encodedPath)
            assertEquals("Bearer read-token", req.headers["Authorization"])
        }
    }

    @Test fun `hazard-pin fixture has the fields the review screen needs`() {
        respond(200, schemas.resolve("fixtures/review-bundle/hazard-pin.json").readText())
        val bundle = (read.getSessionResult(sid) as ApiResult.Ok).value
        assertEquals(ProcessingState.PROCESSED, bundle.session.state)
        val report = bundle.reports.single()
        assertEquals(Severity.HIGH, report.severity)
        assertEquals(GeoVerdict.PIN, report.location?.verdict)
    }

    @Test fun `a 2xx that breaks the contract is a BadResponse`() {
        respond(200, """{"session":{"id":"x"}}""")
        val result = read.getSessionResult(sid)
        assertIs<ApiFailure.BadResponse>(result)
        assertTrue(!result.retryable)
    }

    @Test fun `confirmReport sends If-Match and returns the new ETag`() {
        val report = Json.parseToJsonElement(schemas.resolve("fixtures/review-bundle/hazard-pin.json").readText())
            .jsonObject["reports"]!!.jsonArray[0].toString()
        respond(200, report, "application/json", "ETag" to "\"2\"")

        val result = read.confirmReport("rpt_1", reportEtag(1), ConfirmationRequest(ConfirmationAction.CONFIRM, ConfirmationChannel.VOICE), "idem-1")

        assertIs<ApiResult.Ok<*>>(result)
        assertEquals("\"2\"", result.etag)
        val req = taken()
        assertEquals("/api/v1/reports/rpt_1/confirmations", req.url.encodedPath)
        assertEquals("\"1\"", req.headers["If-Match"])
        assertEquals("idem-1", req.headers["Idempotency-Key"])
        assertEquals("""{"action":"confirm","channel":"voice"}""", req.body!!.utf8())
    }

    @Test fun `412 on a stale ETag is a typed failure`() {
        respond(412, problem(412, "version_conflict"), "application/problem+json")
        val result = read.confirmReport("rpt_1", reportEtag(1), ConfirmationRequest(ConfirmationAction.CANCEL, ConfirmationChannel.SCREEN))
        assertIs<ApiFailure.Http>(result)
        assertEquals("version_conflict", result.problem?.code)
    }

    @Test fun `412 carries the current version and report`() {
        val report = Json.parseToJsonElement(schemas.resolve("fixtures/review-bundle/hazard-pin.json").readText())
            .jsonObject["reports"]!!.jsonArray[0].jsonObject
        val body = Json.parseToJsonElement(problem(412, "version_conflict")).jsonObject +
            mapOf("current_version" to JsonPrimitive(5), "report" to report)
        respond(412, JsonObject(body).toString(), "application/problem+json")

        val result = read.confirmReport("rpt_1", reportEtag(3), ConfirmationRequest(ConfirmationAction.CONFIRM, ConfirmationChannel.VOICE))

        assertIs<ApiFailure.Http>(result)
        assertEquals(5, result.problem?.currentVersion)
        assertEquals(report, result.problem?.report)
    }

    @Test fun `revision ops use op as discriminator`() {
        respond(202, """{"revision_id":"rev_1","version":2,"rerun":"extract"}""", "application/json", "ETag" to "\"2\"")
        val ops = listOf(
            RevisionOp.MovePin(GeoPoint("Point", listOf(-87.63, 41.88))),
            RevisionOp.SetField("/fields/asset_id", JsonPrimitive("P-4471")),
            RevisionOp.SetSeverity(Severity.CRITICAL),
        )
        val result = read.reviseReport("rpt_1", reportEtag(1), RevisionRequest(ops, reason = "worker_edit"))
        assertIs<ApiResult.Ok<RevisionAccepted>>(result)
        assertEquals("extract", result.value.rerun)
        val sent = Json.parseToJsonElement(taken().body!!.utf8()).jsonObject["ops"]!!.jsonArray
        assertEquals(listOf("move_pin", "set_field", "set_severity"), sent.map { it.jsonObject["op"]!!.jsonPrimitive.content })
        assertEquals("critical", sent[2].jsonObject["severity"]!!.jsonPrimitive.content)
    }

    @Test fun `registerDevice`() {
        respond(201, """{"device_id":"dev_7Q2","enrolled_at":"2026-12-10T12:00:00Z"}""")
        val reg = DeviceRegistration("inst-1", "android", "Google", "Pixel 7a", 36, "0.1.0", "MFkw")
        val result = read.registerDevice(reg, "idem-2")
        assertIs<ApiResult.Ok<Device>>(result)
        assertEquals("dev_7Q2", result.value.deviceId)
        val sent = Json.parseToJsonElement(taken().body!!.utf8()).jsonObject
        assertEquals("android", sent["platform"]!!.jsonPrimitive.content)
        assertEquals(36, sent["os_sdk"]!!.jsonPrimitive.content.toInt())
    }

    @Test fun `support tickets go up and come back with the read token`() {
        respond(201, """{"id":"t-1","status":"open","description":"stuck","created_at":"2026-12-17T10:00:00+00:00","replies":[]}""")
        val req = SupportTicketRequest("stuck", "0.1.0", "35", listOf("upload_failed status=503"), SupportQueueState(1, 2, 0, 0))
        val made = read.postSupportTicket(req)
        assertIs<ApiResult.Ok<SupportTicket>>(made)
        assertEquals("open", made.value.status)
        taken().let {
            assertEquals("POST", it.method)
            assertEquals("/api/v1/support/tickets", it.url.encodedPath)
            assertEquals("Bearer read-token", it.headers["Authorization"])
            val sent = Json.parseToJsonElement(it.body!!.utf8()).jsonObject
            assertEquals(setOf("description", "app_version", "os_version", "logs", "queue"), sent.keys)
        }
        respond(200, """{"tickets":[{"id":"t-1","status":"answered","description":"stuck","created_at":"2026-12-17T10:00:00+00:00",""" +
            """"replies":[{"at":"2026-12-17T11:00:00+00:00","message":"fixed on our side"}]}]}""")
        val list = read.listSupportTickets()
        assertIs<ApiResult.Ok<SupportTicketList>>(list)
        assertEquals("fixed on our side", list.value.tickets.single().replies.single().message)
        assertEquals("GET", taken().method)
    }

    private fun flagJson(status: String = "reported", version: Int = 1) =
        """{"id":"flt_${"a".repeat(32)}","version":$version,"hazard_type":"wire_down_unguarded","severity":"high",""" +
            """"status":"$status","point":{"type":"Point","coordinates":[-87.6,41.9]},"identified_by":"u-1",""" +
            """"created_at":"2026-12-17T10:00:00+00:00","updated_at":"2026-12-17T10:00:00+00:00","distance_m":12.5}"""

    @Test fun `faults are filed, listed near a point and moved with the read token`() {
        val point = fieldvoice.core.model.review.GeoPoint("Point", listOf(-87.6, 41.9))
        respond(201, flagJson(), "application/json", "ETag" to "\"1\"")
        val made = read.createHazardFlag(HazardFlagCreate("wire_down_unguarded", fieldvoice.core.model.review.Severity.HIGH, point), "k-1")
        assertIs<ApiResult.Ok<HazardFlag>>(made)
        assertEquals(FaultStatus.REPORTED, made.value.status)
        assertEquals(41.9, made.value.lat)
        taken().let {
            assertEquals("/api/v1/hazard-flags", it.url.encodedPath)
            assertEquals("k-1", it.headers["Idempotency-Key"])
            assertEquals("Bearer read-token", it.headers["Authorization"])
            val sent = Json.parseToJsonElement(it.body!!.utf8()).jsonObject
            assertEquals(setOf("hazard_type", "severity", "point"), sent.keys, "no confirm_new unless asked")
        }

        respond(200, """{"flags":[${flagJson("remediated")}]}""")
        val list = read.listHazardFlags(41.9, -87.6)
        assertIs<ApiResult.Ok<HazardFlagList>>(list)
        assertEquals(FaultStatus.REMEDIATED, list.value.flags.single().status)
        assertEquals(12.5, list.value.flags.single().distanceM)
        taken().let {
            assertEquals("GET", it.method)
            assertEquals("41.9", it.url.queryParameter("lat"))
            assertEquals("-87.6", it.url.queryParameter("lon"))
            assertNull(it.url.queryParameter("radius_m"))
        }

        respond(200, flagJson("in_progress", 2))
        val moved = read.transitionHazardFlag("flt_${"a".repeat(32)}", reportEtag(1), HazardFlagTransition(FaultStatus.IN_PROGRESS))
        assertIs<ApiResult.Ok<HazardFlag>>(moved)
        taken().let {
            assertEquals("/api/v1/hazard-flags/flt_${"a".repeat(32)}/transitions", it.url.encodedPath)
            assertEquals("\"1\"", it.headers["If-Match"])
            assertEquals("""{"to":"in_progress"}""", it.body!!.utf8())
        }
    }

    @Test fun `nearby assets come from a bounding box, with their credits`() {
        respond(200, """{"type":"FeatureCollection","features":[{"type":"Feature","id":"ast_${"b".repeat(32)}",""" +
            """"geometry":{"type":"Point","coordinates":[-87.6,41.9]},"properties":{"source":"osm","external_id":"P-4417",""" +
            """"asset_type":"pole","name":null,"parent_id":null,"attributes":{"height_ft":40},"retired":false,""" +
            """"updated_at":"2026-12-01T00:00:00Z","attribution":"© OpenStreetMap contributors"}}],"next":null,""" +
            """"attributions":["© OpenStreetMap contributors"]}""")
        val page = read.listAssets(-87.61, 41.89, -87.59, 41.91, type = "pole", limit = 200)
        assertIs<ApiResult.Ok<AssetPage>>(page)
        val pole = page.value.features.single()
        assertEquals("P-4417", pole.properties.externalId)
        assertEquals("pole", pole.properties.assetType)
        assertEquals("Point", pole.geometry!!["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("© OpenStreetMap contributors"), page.value.attributions)
        taken().let {
            assertEquals("/api/v1/assets", it.url.encodedPath)
            assertEquals("-87.61,41.89,-87.59,41.91", it.url.queryParameter("bbox"))
            assertEquals("pole", it.url.queryParameter("type"))
            assertEquals("200", it.url.queryParameter("limit"))
            assertNull(it.url.queryParameter("include_retired"))
        }
    }

    @Test fun `a possible duplicate comes back with the existing faults`() {
        respond(409, """{"type":"https://errors.fieldvoice.invalid/possible_duplicate","title":"t","status":409,""" +
            """"code":"possible_duplicate","existing":[${flagJson()}]}""", "application/problem+json")
        val point = fieldvoice.core.model.review.GeoPoint("Point", listOf(-87.6, 41.9))
        val r = read.createHazardFlag(HazardFlagCreate("wire_down_unguarded", fieldvoice.core.model.review.Severity.HIGH, point))
        assertIs<ApiFailure.Http>(r)
        assertEquals("possible_duplicate", r.problem?.code)
        assertEquals(1, r.problem?.existing?.size)
    }

    private fun alertJson(status: String = "active", version: Int = 1, clearedBy: String? = null) =
        """{"id":"alr_${"b".repeat(32)}","version":$version,"alert_type":"roadblock","status":"$status",""" +
            """"point":{"type":"Point","coordinates":[-87.6,41.9]},"note":null,"storm_event_id":null,"created_by":"u-2",""" +
            """"created_at":"2026-12-21T10:00:00+00:00","expires_at":"2026-12-21T22:00:00+00:00",""" +
            """"cleared_by":${clearedBy?.let { "\"$it\"" } ?: "null"},"cleared_at":null,"distance_m":804.7}"""

    @Test fun `crew alerts are reported, listed near a point and cleared with the read token`() {
        val point = fieldvoice.core.model.review.GeoPoint("Point", listOf(-87.6, 41.9))
        respond(201, alertJson(), "application/json", "ETag" to "\"1\"")
        val made = read.createCrewAlert(CrewAlertCreate(CrewAlertType.FLOODING, point), "k-2")
        assertIs<ApiResult.Ok<CrewAlert>>(made)
        assertEquals(CrewAlertType.ROADBLOCK, made.value.alertType)
        taken().let {
            assertEquals("POST", it.method)
            assertEquals("/api/v1/crew-alerts", it.url.encodedPath)
            assertEquals("k-2", it.headers["Idempotency-Key"])
            assertEquals("Bearer read-token", it.headers["Authorization"])
            val sent = Json.parseToJsonElement(it.body!!.utf8()).jsonObject
            assertEquals(setOf("alert_type", "point"), sent.keys, "no note unless given")
            assertEquals("\"flooding\"", sent["alert_type"].toString())
        }

        respond(200, """{"alerts":[${alertJson()}]}""")
        val list = read.listCrewAlerts(41.9, -87.6)
        assertIs<ApiResult.Ok<CrewAlertList>>(list)
        assertEquals(804.7, list.value.alerts.single().distanceM)
        assertEquals(41.9, list.value.alerts.single().lat)
        taken().let {
            assertEquals("GET", it.method)
            assertEquals("41.9", it.url.queryParameter("lat"))
            assertEquals("-87.6", it.url.queryParameter("lon"))
            assertNull(it.url.queryParameter("include_inactive"))
        }

        respond(200, alertJson("cleared", 2, "u-1"))
        val cleared = read.clearCrewAlert("alr_${"b".repeat(32)}")
        assertIs<ApiResult.Ok<CrewAlert>>(cleared)
        assertEquals(CrewAlertStatus.CLEARED, cleared.value.status)
        taken().let {
            assertEquals("POST", it.method)
            assertEquals("/api/v1/crew-alerts/alr_${"b".repeat(32)}/clearance", it.url.encodedPath)
            assertEquals("{}", it.body!!.utf8())
        }
    }

    @Test fun `an alert someone already cleared comes back with the alert`() {
        respond(409, """{"type":"https://errors.fieldvoice.invalid/already_cleared","title":"t","status":409,""" +
            """"code":"already_cleared","alert":${alertJson("cleared", 2, "u-3")}}""", "application/problem+json")
        val r = read.clearCrewAlert("alr_${"b".repeat(32)}")
        assertIs<ApiFailure.Http>(r)
        assertEquals("already_cleared", r.problem?.code)
        assertEquals("u-3", r.problem?.alert?.clearedBy)
    }

    private fun workOrderJson(version: Int = 1, etr: String? = "2026-12-21T22:00:00+00:00") =
        """{"id":"wo_${"c".repeat(32)}","version":$version,"storm_event_id":null,"crew_id":"crw_${"d".repeat(32)}",""" +
            """"status":"assigned","priority":2,"etr":${etr?.let { "\"$it\"" } ?: "null"},"note":"two trees on Elm",""" +
            """"created_by":"u-9","created_at":"2026-12-21T10:00:00+00:00","updated_at":"2026-12-21T10:00:00+00:00",""" +
            """"flags":[{"id":"flt_${"a".repeat(32)}","hazard_type":"wire_down_unguarded","severity":"high","status":"assigned",""" +
            """"point":{"type":"Point","coordinates":[-87.6,41.9]}}]}"""

    @Test fun `work orders are listed and their ETR set with If-Match`() {
        respond(200, """{"work_orders":[${workOrderJson()}]}""")
        val list = read.listWorkOrders()
        assertIs<ApiResult.Ok<WorkOrderList>>(list)
        val wo = list.value.workOrders.single()
        assertEquals(WorkOrderStatus.ASSIGNED, wo.status)
        assertEquals("2026-12-21T22:00:00+00:00", wo.etr)
        assertEquals("wire_down_unguarded", wo.flags.single().hazardType)
        taken().let {
            assertEquals("GET", it.method)
            assertEquals("/api/v1/work-orders", it.url.encodedPath)
            assertEquals("Bearer read-token", it.headers["Authorization"])
        }

        respond(200, workOrderJson(2, "2026-12-21T23:00:00+00:00"), "application/json", "ETag" to "\"2\"")
        val set = read.updateWorkOrder(wo.id, reportEtag(1), WorkOrderPatch(etr = "2026-12-21T23:00:00Z"))
        assertIs<ApiResult.Ok<WorkOrder>>(set)
        taken().let {
            assertEquals("PATCH", it.method)
            assertEquals("/api/v1/work-orders/wo_${"c".repeat(32)}", it.url.encodedPath)
            assertEquals("\"1\"", it.headers["If-Match"])
            assertEquals("""{"etr":"2026-12-21T23:00:00Z"}""", it.body!!.utf8())
        }

        respond(200, workOrderJson(3, null))
        val cleared = read.updateWorkOrder(wo.id, reportEtag(2), WorkOrderPatch(clearEtr = true))
        assertIs<ApiResult.Ok<WorkOrder>>(cleared)
        assertNull(cleared.value.etr)
        assertEquals("""{"clear_etr":true}""", taken().body!!.utf8())
    }

    @Test fun `the briefing is asked around a point, or the crew's work alone (T6_35)`() {
        val pt = """{"type":"Point","coordinates":[-97.1,32.7]}"""
        respond(200, """{"generated_at":"2026-12-21T12:00:00Z","radius_m":8046.7,"storm_events":[{"id":"stm_1","name":"Ice storm","exercise":false}],""" +
            """"territories":[{"id":"t1","name":"North"}],"access_ends_at":"2026-12-24T12:00:00Z",""" +
            """"work_orders":[{"id":"wo_1","status":"assigned","priority":1,"etr":null,"flag_ids":["hf_1"]}],""" +
            """"hazards":[{"id":"hf_1","hazard_type":"wire_down","severity":"critical","status":"assigned","point":$pt,"distance_m":120.5}],""" +
            """"critical_loads":[{"id":"cl_1","category":"hospital","name":"Mercy","point":$pt,"distance_m":900}],""" +
            """"crew_alerts":[{"id":"ca_1","alert_type":"roadblock","expires_at":"2026-12-21T16:00:00Z","point":$pt,"distance_m":50}]}""")
        val b = read.getBriefing(32.7, -97.1)
        assertIs<ApiResult.Ok<Briefing>>(b)
        assertEquals("Ice storm", b.value.stormEvents.single().name)
        assertEquals(listOf("hf_1"), b.value.workOrders.single().flagIds)
        assertEquals("critical", b.value.hazards.single().severity)
        assertEquals("Mercy", b.value.criticalLoads.single().name)
        assertEquals("North", b.value.territories!!.single().name)
        taken().let {
            assertEquals("/api/v1/briefing", it.url.encodedPath)
            assertEquals("32.7", it.url.queryParameter("lat"))
            assertEquals("Bearer read-token", it.headers["Authorization"])
        }

        respond(200, """{"generated_at":"2026-12-21T12:00:00Z","radius_m":1,"storm_events":[],"territories":null,"access_ends_at":null,""" +
            """"work_orders":[],"hazards":[],"critical_loads":[],"crew_alerts":[]}""")
        assertNull((read.getBriefing() as ApiResult.Ok).value.territories)
        assertNull(taken().url.queryParameter("lat"))
    }

    @Test fun `a guest enrolment sends no token and never prints the password (T6_35)`() {
        respond(201, """{"username":"guest-abcd2345","password":"one-time-pw","org":"acme","user_id":"6f1c2b9e-1a2b-4c3d-8e9f-0a1b2c3d4e5f",""" +
            """"expires_at":"2026-12-24T12:00:00Z","storm_event_id":"stm_1","territory_id":"t1","work_functions":["line"],""" +
            """"crew_id":null,"password_change_required":true}""", "application/json", "Cache-Control" to "no-store")
        val g = read.enrolGuest(GuestEnrolmentRequest("ABCD-EFGH-JKMN", "Pat Lee", "Contractor Co"))
        assertIs<ApiResult.Ok<GuestAccount>>(g)
        assertEquals("guest-abcd2345", g.value.username)
        assertTrue("one-time-pw" !in g.value.toString())
        taken().let {
            assertEquals("/api/v1/mutual-aid/enrolments", it.url.encodedPath)
            assertNull(it.headers["Authorization"])
            assertEquals("""{"code":"ABCD-EFGH-JKMN","display_name":"Pat Lee","company":"Contractor Co"}""", it.body!!.utf8())
        }
        respond(410, problem(410, "code_expired"))
        assertEquals("code_expired", (read.enrolGuest(GuestEnrolmentRequest("ABCD-EFGH-JKMN", "Pat", "Co")) as ApiFailure.Http).problem?.code)
    }

    @Test fun `the catalogue is fetched with If-None-Match and decodes lists, materials and templates`() {
        val body = """{"lists":{"hazard_type":[{"code":"wire_down","name":"Wire down","attrs":{"severity":"critical","safety":"yes",""" +
            """"default":true},"sort":0}],"damage_code":[],"circuit":[],"asset_id_format":[]},""" +
            """"materials":[{"code":"XARM8","name":"Crossarm","unit":"each","category":null}],""" +
            """"templates":[{"code":"damage_checklist","version":1,"kind":"checklist","name":"Damage","body":{"items":""" +
            """[{"id":"spans","text":"Spans down","kind":"number","unit":"spans","min":0}]},"created_at":"2026-12-23T00:00:00Z"}],""" +
            """"etag":"\"c1\""}"""
        respond(200, body, "application/json", "ETag" to "\"c1\"")
        val c = read.getCatalogue()
        assertIs<ApiResult.Ok<Catalogue?>>(c)
        assertEquals("\"c1\"", c.value!!.etag)
        assertEquals(true, c.value!!.hazards.single().safety)
        assertEquals("spans", c.value!!.checklists.single().body.items.single().unit)
        taken().let {
            assertEquals("/api/v1/setup/catalogue", it.url.encodedPath)
            assertNull(it.headers["If-None-Match"])
        }
        respond(304)
        val same = read.getCatalogue("\"c1\"")
        assertIs<ApiResult.Ok<Catalogue?>>(same)
        assertNull(same.value)
        assertEquals("\"c1\"", taken().headers["If-None-Match"])
    }

    @Test fun `the offline map asks for the basemap, streams it with resume, and lists the crew's zones`() {
        respond(200, """{"layers":[],"basemap":{"href":"/api/v1/basemap.pmtiles","attribution":"© OpenStreetMap","bytes":12}}""", "application/json")
        val t = read.listTileLayers()
        assertIs<ApiResult.Ok<TileLayers>>(t)
        assertEquals(12L, t.value.basemap!!.bytes)
        assertEquals("/api/v1/tiles", taken().url.encodedPath)

        respond(200, "PMTiles", "application/vnd.pmtiles", "ETag" to "\"b1\"")
        var got = ""
        val whole = read.getBasemap { s, b -> assertEquals(false, b.append); got = s.readBytes().decodeToString() }
        assertIs<ApiResult.Ok<BasemapBody?>>(whole)
        assertEquals("\"b1\"", whole.value!!.etag)
        assertEquals("PMTiles", got)
        taken().let { assertNull(it.headers["Range"]); assertNull(it.headers["If-None-Match"]) }

        respond(206, "Tiles", "application/vnd.pmtiles", "ETag" to "\"b1\"")
        val rest = read.getBasemap(resumeFrom = 2, ifRange = "\"b1\"") { s, b -> assertEquals(true, b.append); s.readBytes() }
        assertIs<ApiResult.Ok<BasemapBody?>>(rest)
        assertEquals(true, rest.value!!.append)
        taken().let { assertEquals("bytes=2-", it.headers["Range"]); assertEquals("\"b1\"", it.headers["If-Range"]) }

        respond(304)
        val same = read.getBasemap(ifNoneMatch = "\"b1\"") { _, _ -> error("no body on a 304") }
        assertIs<ApiResult.Ok<BasemapBody?>>(same)
        assertNull(same.value)
        assertEquals("\"b1\"", taken().headers["If-None-Match"])

        val zone = """{"id":"pz_1","version":2,"storm_event_id":"stm_1","name":"North","crew_id":"crw_1","status":"assigned",""" +
            """"geometry":{"type":"MultiPolygon","coordinates":[[[[0,0],[1,0],[1,1],[0,0]]]]},"created_by":"u","created_at":"t","updated_at":"t"}"""
        respond(200, """{"zones":[$zone]}""", "application/json")
        val zones = read.listPatrolZones(mine = true)
        assertIs<ApiResult.Ok<PatrolZoneList>>(zones)
        assertEquals("North", zones.value.zones.single().name)
        taken().let { assertEquals("/api/v1/patrol-zones", it.url.encodedPath); assertEquals("true", it.url.queryParameter("mine")) }
    }

    @Test fun `the guide manifest is fetched with If-None-Match and a guide file streamed`() {
        val gid = "gde_${"d".repeat(32)}"
        val entry = """{"id":"$gid","title":"Setting a pole","work_functions":["line"],"version":2,"sha256":"${"a".repeat(64)}",""" +
            """"size":5,"content_type":"application/pdf","href":"/api/v1/guides/$gid/versions/2/content"}"""
        respond(200, """{"guides":[$entry],"etag":"\"e1\""}""", "application/json", "ETag" to "\"e1\"")
        val m = read.getGuideManifest()
        assertIs<ApiResult.Ok<GuideManifest?>>(m)
        assertEquals("\"e1\"", m.value!!.etag)
        assertEquals(listOf("line"), m.value!!.guides.single().workFunctions)
        assertEquals("application/pdf", m.value!!.guides.single().contentType)
        taken().let {
            assertEquals("/api/v1/guides/manifest", it.url.encodedPath)
            assertNull(it.headers["If-None-Match"])
        }

        respond(304)
        val same = read.getGuideManifest("\"e1\"")
        assertIs<ApiResult.Ok<GuideManifest?>>(same)
        assertEquals(304, same.status)
        assertNull(same.value)
        assertEquals("\"e1\"", taken().headers["If-None-Match"])

        respond(200, "%PDF-", "application/pdf")
        var got = ""
        val file = read.getGuideContent(gid, 2) { got = it.readBytes().decodeToString() }
        assertIs<ApiResult.Ok<Unit>>(file)
        assertEquals("%PDF-", got)
        assertEquals("/api/v1/guides/$gid/versions/2/content", taken().url.encodedPath)

        respond(404, """{"type":"about:blank","title":"Not found","status":404,"code":"not_found"}""", "application/problem+json")
        assertIs<ApiFailure.Http>(read.getGuideContent(gid, 3) { error("no body for a 404") })
    }

    @Test fun `the scouter's state is put on the device with the read token and the server's answer read (T7_12)`() {
        val device = "0b0c6a1e-3a3c-4c55-9b55-1a2b3c4d5e6f"
        respond(200, """{"state":"verifying","since":"2026-12-23T12:00:00+00:00","applied":true,""" +
            """"position_source":"last_report","position":{"lat":41.8,"lon":-87.6},"last_fix_at":"2026-12-23T11:00:00+00:00",""" +
            """"battery":80,"session_id":"$sid","work_order_id":null}""")
        val r = read.putScouterState(device, ScouterStateReport(ScouterStateName.AVAILABLE, "2026-12-23T12:00:01Z", battery = 80, shiftId = "shift-1"))
        assertIs<ApiResult.Ok<ScouterState>>(r)
        assertEquals(ScouterStateName.VERIFYING, r.value.state)
        assertEquals(StatePosition(41.8, -87.6), r.value.position)
        assertEquals(sid, r.value.sessionId)
        taken().let {
            assertEquals("PUT", it.method)
            assertEquals("/api/v1/devices/$device/state", it.url.encodedPath)
            assertEquals("Bearer read-token", it.headers["Authorization"])
            assertEquals("""{"state":"available","at":"2026-12-23T12:00:01Z","battery":80,"shift_id":"shift-1"}""", it.body!!.utf8())
        }
        respond(429, problem(429, "rate_limited"), "application/problem+json", "Retry-After" to "12")
        val limited = read.putScouterState(device, ScouterStateReport(ScouterStateName.AVAILABLE, "2026-12-23T12:00:02Z"))
        assertIs<ApiFailure.Http>(limited)
        assertEquals(429, limited.status)
    }
    @Test fun `the inbox and its receipts`() {
        val device = "11111111-2222-3333-4444-555555555555"
        val mid = "msg_" + "a".repeat(32)
        respond(200, """{"messages":[{"id":"$mid","created_at":"2026-12-23T12:00:00+00:00","from_name":"Dana","crew_name":null,""" +
            """"text":"Check the feeder on Elm","priority":"urgent","refs":{"flag_id":"flt_${"b".repeat(32)}"},"expires_at":null,""" +
            """"receipt":{"delivered_at":null,"spoken_at":null,"acknowledged_at":null,"ack_via":null,"reply":null}}],""" +
            """"next":{"after":"$mid"}}""")
        val page = read.listDeviceMessages(device, after = "msg_" + "0".repeat(32), limit = 50)
        assertIs<ApiResult.Ok<InboxPage>>(page)
        val m = page.value.messages.single()
        assertEquals(MessagePriority.URGENT, m.priority)
        assertEquals("flt_" + "b".repeat(32), m.refs.flagId)
        assertEquals(mid, page.value.next?.after)
        taken().let {
            assertEquals("GET", it.method)
            assertEquals("/api/v1/devices/$device/messages", it.url.encodedPath)
            assertEquals("msg_" + "0".repeat(32), it.url.queryParameter("after"))
            assertEquals("50", it.url.queryParameter("limit"))
            assertEquals("Bearer read-token", it.headers["Authorization"])
        }
        respond(200, """{"message_id":"$mid","applied":true,"receipt":{"delivered_at":"2026-12-23T12:00:01+00:00",""" +
            """"spoken_at":null,"acknowledged_at":"2026-12-23T12:00:05+00:00","ack_via":"voice","reply":null}}""")
        val r = read.postMessageReceipt(mid, MessageReceiptPost(device, acknowledgedAt = "2026-12-23T12:00:05Z", ackVia = AckVia.VOICE))
        assertIs<ApiResult.Ok<MessageReceiptResult>>(r)
        assertEquals(AckVia.VOICE, r.value.receipt.ackVia)
        taken().let {
            assertEquals("POST", it.method)
            assertEquals("/api/v1/messages/$mid/receipts", it.url.encodedPath)
            assertEquals("""{"device_id":"$device","acknowledged_at":"2026-12-23T12:00:05Z","ack_via":"voice"}""", it.body!!.utf8())
        }
        respond(409, problem(409, "already_replied"), "application/problem+json")
        val again = read.postMessageReceipt(mid, MessageReceiptPost(device, reply = "on it"))
        assertIs<ApiFailure.Http>(again)
        assertEquals("already_replied", again.problem?.code)
    }
}
