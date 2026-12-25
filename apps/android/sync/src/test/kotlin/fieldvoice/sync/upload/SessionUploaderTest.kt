package fieldvoice.sync.upload

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.storage.Retention
import fieldvoice.storage.RetentionConfig
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.ChunkStatus
import fieldvoice.sync.auth.ApiClients
import fieldvoice.sync.auth.AuthHarness
import fieldvoice.sync.auth.TokenSlot
import fieldvoice.sync.auth.UPLOAD_SCOPE
import fieldvoice.sync.auth.json
import fieldvoice.sync.auth.next
import fieldvoice.sync.auth.tokenJson
import fieldvoice.sync.trust.OrgKeyFixture
import fieldvoice.sync.trust.TestTrust
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `SessionUploader.syncOnce` against the T2.4 server's semantics (08 §9.3 upload cases, JVM). */
@RunWith(RobolectricTestRunner::class)
class SessionUploaderTest {
    private val phone = Phone()
    private val api = FakeApi()

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun sync(u: SessionUploader, sid: String, owner: String = LeaseOwners.WORKER) = runBlocking { u.syncOnce(sid, owner) }

    @Test fun `chunks stream while recording, then events, trail and finalize after the seal`() {
        val sid = phone.record(chunks = 2)
        val u = phone.uploader(api.client())

        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /sessions/$sid", "PUT /sessions/$sid/chunks/1", "PUT /sessions/$sid/chunks/2"), api.log)
        assertTrue(phone.row(sid).serverAcked)
        assertEquals(SessionStatus.RECORDING, phone.row(sid).status)
        assertEquals("0", api.requests[1].headers["X-Chunk-Offset-Ms"])
        assertEquals("30000", api.requests[2].headers["X-Chunk-Offset-Ms"])
        assertEquals("30000", api.requests[2].headers["X-Chunk-Duration-Ms"])

        phone.addChunk(sid)
        val m = phone.seal(sid)
        api.log.clear()
        assertEquals(SyncOutcome.Done, sync(u, sid))
        assertEquals(
            listOf(
                "PUT /sessions/$sid/chunks/3", "PUT /sessions/$sid/events/1",
                "PUT /devices/$DEVICE/trail/$sid", "POST /sessions/$sid/finalize",
            ),
            api.log,
        )
        val row = phone.row(sid)
        assertEquals(SessionStatus.UPLOADED, row.status)
        assertTrue(row.committedUtcMs != null)
        assertNull(row.leaseOwner, "lease released")
        assertTrue(runBlocking { phone.repo.chunks(sid) }.all { it.status == ChunkStatus.UPLOADED })
        // The events part is the whole events.jsonl, byte for byte; the trail batch has the slice's points.
        assertTrue(api.parts[sid]!![1]!!.contentEquals(phone.store.readPackageFile(SessionId(sid), "events.jsonl")))
        assertEquals(m.files.trail!!.sha256, api.trail["$DEVICE/$sid"])
        // Acked by the verified receipt (T5.5); the files stay until retention shreds them.
        assertEquals(row.committedUtcMs, row.ackedUtcMs)
        assertEquals(api.receipts[sid], row.receiptJws)
        assertTrue(phone.store.dir(SessionId(sid)).manifest.exists())

        // A repeat is a no-op.
        api.log.clear()
        assertEquals(SyncOutcome.Done, sync(u, sid))
        assertEquals(emptyList(), api.log)
    }

    @Test fun `an urgent Session sends its events so far while recording, again only when they change`() {
        val sid = phone.record(chunks = 1, urgent = true)
        var live = "{\"seq\":0}\n".toByteArray()
        val u = phone.uploader(api.client(), liveEvents = { if (it == sid) live else null })

        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /sessions/$sid", "PUT /sessions/$sid/chunks/1", "PUT /sessions/$sid/partial-events"), api.log)
        assertEquals(true, api.urgentOpens[sid])
        assertTrue(api.partials[sid]!!.contentEquals(live))
        assertEquals("sha-256=:" + java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(live)) + ":", api.requests[2].headers["Repr-Digest"])

        api.log.clear()
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(emptyList(), api.log, "same events: nothing sent")

        live += "{\"seq\":1}\n".toByteArray()
        phone.addChunk(sid)
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /sessions/$sid/chunks/2", "PUT /sessions/$sid/partial-events"), api.log)
        assertTrue(api.partials[sid]!!.contentEquals(live))
    }

    @Test fun `an urgent Session sends its lead-in once, right after the open`() {
        val sid = phone.record(chunks = 1, urgent = true)
        val start = phone.store.readOpen(SessionId(sid))!!.start.monoNs
        var asked: Triple<Int, Long, Long>? = null
        val fix = TrailPoint(start - 5_000_000_000L, 7, TrailTier.RAW, 39.96, -83.0, LocationProvider.FUSED, accM = 5.0)
        val u = phone.uploader(api.client(), leadIn = { b, from, to -> asked = Triple(b, from, to); listOf(fix) })

        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        val lead = LeadIn.batchId(sid)
        assertEquals(listOf("PUT /sessions/$sid", "PUT /devices/$DEVICE/trail/$lead", "PUT /sessions/$sid/chunks/1"), api.log)
        assertEquals(Triple(7, start - LeadIn.BEFORE_NS, start + LeadIn.AFTER_NS), asked)
        api.log.clear()
        phone.addChunk(sid)
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /sessions/$sid/chunks/2"), api.log, "the lead-in went once")
    }

    @Test fun `a lead-in with no fix yet waits, and a refused one is not sent again`() {
        val sid = phone.record(chunks = 1, urgent = true)
        var points: List<TrailPoint>? = null
        val u = phone.uploader(api.client(), leadIn = { _, _, _ -> points })
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /sessions/$sid", "PUT /sessions/$sid/chunks/1"), api.log)

        val start = phone.store.readOpen(SessionId(sid))!!.start.monoNs
        points = listOf(TrailPoint(start, 7, TrailTier.RAW, 39.96, -83.0, LocationProvider.FUSED, accM = 5.0))
        api.failNext("/trail/", 403, "trail_upload_off")
        api.log.clear()
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /devices/$DEVICE/trail/${LeadIn.batchId(sid)}"), api.log)
        api.log.clear()
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(emptyList(), api.log)
    }

    @Test fun `the lead-in id is the server's`() {
        // services/api tests/test_trailupload.py checks the same vector against devices.lead_batch_id
        assertEquals("01JF8Z3Q4RS58NZBHRFQCPAV20", LeadIn.batchId("01JF8Z3Q4R5S6T7V8W9XAYBZC0"))
    }

    @Test fun `a plain Session never sends partial events`() {
        val sid = phone.record(chunks = 1)
        val u = phone.uploader(api.client(), liveEvents = { "{}\n".toByteArray() })
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /sessions/$sid", "PUT /sessions/$sid/chunks/1"), api.log)
        assertEquals(false, api.urgentOpens[sid])
    }

    @Test fun `a hint after the start re-opens the Session with urgent_hint, then sends the events`() {
        val sid = phone.record(chunks = 1)
        val u = phone.uploader(api.client(), liveEvents = { "{}\n".toByteArray() })
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(false, api.urgentOpens[sid])

        runBlocking { phone.repo.markUrgent(sid) }
        api.log.clear()
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(listOf("PUT /sessions/$sid", "PUT /sessions/$sid/partial-events"), api.log)
        assertEquals(true, api.urgentOpens[sid], "the repeat open carries the hint")
        assertTrue(phone.row(sid).serverAcked)
        // open.json on the phone is untouched: the hint lives in the events and the manifest
        assertEquals(null, phone.store.readOpen(SessionId(sid))!!.urgentHint)
    }

    @Test fun `a refused partial copy doesn't stop the upload, a transient failure retries`() {
        val sid = phone.record(chunks = 1, urgent = true)
        val u = phone.uploader(api.client(), liveEvents = { "{}\n".toByteArray() })
        api.failNext("partial-events", 409, "invalid_transition")
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertEquals(null, api.partials[sid])
        api.failNext("partial-events", 503, "unavailable")
        assertIs<SyncOutcome.Retry>(sync(u, sid))
        assertEquals(SyncOutcome.MoreLater, sync(u, sid))
        assertTrue(api.partials[sid] != null)
    }

    @Test fun `chunks recovered by the sealer but never indexed are reconciled from the manifest`() {
        val sid = phone.record(chunks = 1)
        phone.addChunk(sid, record = false) // process death before the Room row
        phone.seal(sid)
        assertEquals(SyncOutcome.Done, sync(phone.uploader(api.client()), sid))
        assertEquals(setOf(1, 2), api.chunks[sid]!!.keys)
    }

    @Test fun `a disconnect after the server stored a chunk is retried idempotently`() {
        val sid = phone.record(chunks = 3)
        phone.seal(sid)
        api.storeThenDisconnect("/chunks/2")
        val u = phone.uploader(api.client())

        val first = sync(u, sid)
        assertIs<SyncOutcome.Retry>(first)
        assertEquals(SessionStatus.UPLOADING, phone.row(sid).status)
        assertEquals(1, phone.row(sid).attempts)
        assertEquals(listOf(ChunkStatus.UPLOADED, ChunkStatus.ENCODED, ChunkStatus.ENCODED), runBlocking { phone.repo.chunks(sid) }.map { it.status })

        assertEquals(SyncOutcome.Done, sync(u, sid))
        // Chunk 2 was sent twice; the second answer was the duplicate, nothing was overwritten.
        assertEquals(2, api.log.count { it.endsWith("/chunks/2") })
        assertEquals(3, api.chunks[sid]!!.size)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `a squatted chunk is not a failure - finalize drops the other bytes and ours go up (contract 4)`() {
        val sid = phone.record(chunks = 2)
        api.opens[sid] = DEVICE
        // Someone else stored other bytes at seq 2 before the phone did.
        api.chunks[sid] = java.util.concurrent.ConcurrentHashMap(mapOf(2 to "f".repeat(64)))
        val u = phone.uploader(api.client())

        assertEquals(SyncOutcome.MoreLater, sync(u, sid), "while recording: carry on")
        assertEquals(1, api.log.count { it.endsWith("/chunks/2") })
        assertEquals(SyncOutcome.MoreLater, sync(u, sid), "not PUT again on every kick")
        assertEquals(1, api.log.count { it.endsWith("/chunks/2") })

        val m = phone.seal(sid)
        assertEquals(SyncOutcome.Done, sync(u, sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        assertEquals(m.audio.chunks.single { it.seq == 2 }.sha256, api.chunks[sid]!![2], "the manifest's bytes are stored now")
        assertEquals(2, api.log.count { it == "POST /sessions/$sid/finalize" }, "202 with seq 2 missing, then 200")
        assertEquals(2, api.log.count { it.endsWith("/chunks/2") })
    }

    @Test fun `a squatted events part is not a failure - finalize drops it and ours goes up (contract 4)`() {
        val sid = phone.record(chunks = 1)
        val m = phone.seal(sid)
        api.opens[sid] = DEVICE
        // Someone else stored a part 1 before the phone did.
        api.parts[sid] = java.util.concurrent.ConcurrentHashMap(mapOf(1 to "{\"forged\":1}\n".toByteArray()))
        val u = phone.uploader(api.client())

        assertEquals(SyncOutcome.Done, sync(u, sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        assertEquals(m.files.events.sha256, sha256Hex(api.parts[sid]!!.getValue(1)), "the phone's part is stored now")
        assertEquals(2, api.log.count { it == "POST /sessions/$sid/finalize" }, "202 with part 1 missing, then 200")
        assertEquals(2, api.log.count { it.endsWith("/events/1") })
    }

    @Test fun `another 409 on a chunk is still a bug alarm - FAILED, never overwritten`() {
        val sid = phone.record(chunks = 2)
        phone.seal(sid)
        api.failNext("/chunks/2", 409, "session_conflict")

        val out = sync(phone.uploader(api.client()), sid)

        assertIs<SyncOutcome.Failed>(out)
        val row = phone.row(sid)
        assertEquals(SessionStatus.FAILED, row.status)
        assertTrue(row.lastError!!.startsWith("bug: 409 session_conflict"), row.lastError)
        assertTrue(api.log.none { "finalize" in it })
    }

    @Test fun `a permanent error while recording is recorded and fails the Session after the seal`() {
        val sid = phone.record(chunks = 1)
        api.failNext("/chunks/1", 422, "digest_mismatch")
        val u = phone.uploader(api.client())

        assertIs<SyncOutcome.Failed>(sync(u, sid))
        assertEquals(SessionStatus.RECORDING, phone.row(sid).status, "capture owns an open Session")
        assertTrue(phone.row(sid).lastError!!.contains("422"))
    }

    @Test fun `403 device not owned fails with a notice, not a bug alarm`() {
        val sid = phone.record(chunks = 1, device = "11111111-2222-3333-4444-555555555555")
        phone.seal(sid)
        assertIs<SyncOutcome.Failed>(sync(phone.uploader(api.client()), sid))
        assertEquals("403 device_not_owned on OPEN", phone.row(sid).lastError)
    }

    @Test fun `Retry-After is reported to the scheduler and recorded`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        api.failNext("/chunks/1", 503, "unavailable", retryAfter = 120)

        val out = sync(phone.uploader(api.client()), sid)

        assertEquals(120_000L, assertIs<SyncOutcome.Retry>(out).afterMs)
        assertEquals(phone.clock() + 120_000, phone.row(sid).nextAttemptUtcMs)
        assertEquals(SessionStatus.UPLOADING, phone.row(sid).status)
    }

    @Test fun `the other uploader's lease is respected`() {
        val sid = phone.record(chunks = 1)
        assertTrue(runBlocking { phone.repo.acquireLease(sid, LeaseOwners.WORKER) })

        assertEquals(SyncOutcome.Leased, sync(phone.uploader(api.client()), sid, LeaseOwners.SERVICE))
        assertEquals(emptyList(), api.log)

        // Once the worker's lease lapses (it died), the service takes over.
        phone.clock.advance(3 * 60_000)
        assertEquals(SyncOutcome.MoreLater, sync(phone.uploader(api.client()), sid, LeaseOwners.SERVICE))
    }

    @Test fun `no upload client means wait for sign-in, nothing sent`() {
        val sid = phone.record(chunks = 1)
        assertIs<SyncOutcome.WaitForSignIn>(sync(phone.uploader(null), sid))
        assertIs<SyncOutcome.WaitForSignIn>(sync(phone.uploader(api.client(token = { null })), sid))
        assertEquals(emptyList(), api.log)
        assertNull(phone.row(sid).leaseOwner)
    }

    @Test fun `a Session recorded before enrolment waits, then is adopted by the enrolled device`() {
        val sid = phone.record(chunks = 1, device = SessionFileStore.UNENROLLED, user = SessionFileStore.UNENROLLED)
        phone.seal(sid)
        val before = phone.row(sid).manifestSha256

        assertIs<SyncOutcome.WaitForSignIn>(sync(phone.uploader(api.client(), identity = null), sid))
        assertEquals(emptyList(), api.log)

        assertEquals(SyncOutcome.Done, sync(phone.uploader(api.client()), sid))
        val open = FieldVoiceJson.decodeFromString(SessionOpen.serializer(), String(api.requests.first().body!!.toByteArray()))
        assertEquals(DEVICE, open.device.deviceId)
        assertEquals(USER, open.userId)
        // The package on disk says what the server got, and the row's digest follows the rewritten manifest.
        val m = phone.store.readManifest(SessionId(sid))!!
        assertEquals(DEVICE, m.device.deviceId)
        assertEquals(USER, m.userId)
        assertEquals(phone.store.manifestSha256(SessionId(sid)), phone.row(sid).manifestSha256)
        assertNotEquals(before, phone.row(sid).manifestSha256)
        assertTrue(fieldvoice.storage.Sealer(phone.store, { _, _ -> emptyList() }, { _, _, _ -> emptyList() }).verify(SessionId(sid)))
    }

    @Test fun `finalize 202 sends exactly the missing parts again, once`() {
        val sid = phone.record(chunks = 2)
        phone.seal(sid)
        val u = phone.uploader(api.client())
        // The server "loses" chunk 1 after storing it (e.g. restored from an older backup).
        api.fault({ it.url.encodedPath.endsWith("/finalize") }) { req ->
            api.chunks[sid]!!.remove(1)
            api.dispatch(req).also { api.log.removeAt(api.log.size - 1); api.requests.removeAt(api.requests.size - 1) }
        }

        assertEquals(SyncOutcome.Done, sync(u, sid))
        assertEquals(2, api.log.count { it.endsWith("/chunks/1") })
        assertEquals(2, api.log.count { it.endsWith("/finalize") })
    }

    @Test fun `404 after open re-opens the Session once`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        val u = phone.uploader(api.client())
        assertEquals(SyncOutcome.Done, sync(u, sid))

        // A second Session: its chunk went up while recording, then the server forgot it (dev database reset).
        val sid2 = phone.record(chunks = 1)
        assertEquals(SyncOutcome.MoreLater, sync(u, sid2))
        api.opens.remove(sid2)
        api.chunks.remove(sid2)
        phone.seal(sid2)
        api.log.clear()

        assertEquals(SyncOutcome.Done, sync(u, sid2))
        // events → 404 → open again → events; finalize → 202 (chunk 1 missing) → chunk 1 → finalize 200.
        assertEquals(
            listOf(
                "PUT /sessions/$sid2/events/1", "PUT /sessions/$sid2", "PUT /sessions/$sid2/events/1",
                "PUT /devices/$DEVICE/trail/$sid2", "POST /sessions/$sid2/finalize", "PUT /sessions/$sid2/chunks/1",
                "POST /sessions/$sid2/finalize",
            ),
            api.log,
        )
    }

    @Test fun `events split into line-aligned parts whose concatenation is events_jsonl`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        val bytes = phone.store.readPackageFile(SessionId(sid), "events.jsonl")
        val u = phone.uploader(api.client(), partBytes = 200)

        assertEquals(SyncOutcome.Done, sync(u, sid))
        val parts = api.parts[sid]!!.toSortedMap().values.toList()
        assertTrue(parts.size >= 2, "parts: ${parts.size}")
        assertTrue(parts.reduce { a, b -> a + b }.contentEquals(bytes))
        parts.forEach { assertEquals('\n'.code.toByte(), it.last()) }
    }

    @Test fun `401 refreshes the upload slot once and retries, a second 401 waits for sign-in`() {
        AuthHarness().use { h ->
            val auth = h.manager()
            h.signIn(auth)
            val clients = ApiClients(h.config.copy(apiBaseUrl = api.base), h.http, auth)
            val sid = phone.record(chunks = 1)
            phone.seal(sid)
            api.failNext("/sessions/$sid", 401, "unauthorized")
            h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-1", n = 1)))
            h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-2", n = 2)))

            assertEquals(SyncOutcome.Done, phone.uploader(clients.upload).let { runBlocking { it.syncOnce(sid, LeaseOwners.WORKER) } })
            assertEquals("refresh_token", h.idp.next().let { it.body!!.utf8().substringAfter("grant_type=").substringBefore('&') })
            val tokens = api.requests.take(2).map { it.headers["Authorization"] }
            assertNotEquals(tokens[0], tokens[1], "the retry carries the refreshed token")

            val sid2 = phone.record(chunks = 1)
            api.failNext("/sessions/$sid2", 401, "unauthorized")
            api.failNext("/sessions/$sid2", 401, "unauthorized")
            val out = runBlocking { phone.uploader(clients.upload).syncOnce(sid2, LeaseOwners.WORKER) }
            assertIs<SyncOutcome.WaitForSignIn>(out)
            assertEquals(SessionStatus.RECORDING, phone.row(sid2).status, "work stays queued")
            assertIs<fieldvoice.sync.auth.AuthState.SignInRequired>(auth.state.value)
            assertEquals(TokenSlot.UPLOAD, (auth.state.value as fieldvoice.sync.auth.AuthState.SignInRequired).slot)
        }
    }

    @Test fun `splitLines keeps whole lines and never exceeds the limit unless one line does`() {
        fun lines(vararg n: Int) = n.joinToString("") { "x".repeat(it - 1) + "\n" }.toByteArray()
        assertEquals(listOf(10, 10), SessionUploader.splitLines(lines(5, 5, 5, 5), 10).map { it.size })
        assertEquals(listOf(5, 30, 5), SessionUploader.splitLines(lines(5, 30, 5), 10).map { it.size })
        assertEquals(listOf(9), SessionUploader.splitLines(lines(4, 5), 10).map { it.size })
        assertEquals(emptyList(), SessionUploader.splitLines(ByteArray(0), 10))
        val noTrailingNewline = "aaaa\nbbbbbbbb".toByteArray()
        assertEquals(listOf(5, 8), SessionUploader.splitLines(noTrailingNewline, 10).map { it.size })
    }

    // ---- T5.4: signed manifest, signed receipt ----------------------------------------------------

    @Test fun `a receipt signed by another key is rejected, the Session stays UPLOADING and asks again later`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        api.orgKey = OrgKeyFixture() // not the key the phone pinned
        val out = sync(phone.uploader(api.client()), sid)
        assertIs<SyncOutcome.Retry>(out)
        assertEquals(SessionUploader.RECEIPT_RETRY_MS, out.afterMs)
        assertTrue("receipt rejected" in out.reason, out.reason)
        assertEquals(SessionStatus.UPLOADING, phone.row(sid).status)
        assertEquals(1, api.finalized[sid])

        api.orgKey = TestTrust.orgKey // the right key again: the idempotent finalize signs a good receipt
        assertEquals(SyncOutcome.Done, sync(phone.uploader(api.client()), sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `a rotated org key is accepted through its endorsement`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        val next = OrgKeyFixture()
        api.endorsements = listOf(TestTrust.orgKey.endorse(next, 2))
        api.orgKey = next
        val pins = TestTrust.pinned()
        assertEquals(SyncOutcome.Done, sync(phone.uploader(api.client(), trust = TestTrust.phone(pins)), sid))
        assertEquals(listOf(TestTrust.orgKey.kid, next.kid), pins.pinned().map { it.kid })
    }

    @Test fun `a validly signed receipt for another manifest is a bug, not an ack`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        api.receiptPayload = { it.copy(manifestSha256 = "0".repeat(64)) }
        val out = sync(phone.uploader(api.client()), sid)
        assertIs<SyncOutcome.Failed>(out)
        assertTrue("another manifest" in out.reason, out.reason)
        assertEquals(SessionStatus.FAILED, phone.row(sid).status)
    }

    @Test fun `the manifest is signed with the device key the server enrolled`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        api.deviceKey = fieldvoice.sync.auth.SoftDeviceKey().pair.public // the server holds another key for this device
        val out = sync(phone.uploader(api.client()), sid)
        assertIs<SyncOutcome.Failed>(out)
        assertTrue("422 manifest_signature_invalid" in out.reason, out.reason)
    }

    /** [TestTrust.phone] that counts its signatures. */
    private class CountingTrust(private val inner: fieldvoice.sync.trust.UploadTrust = TestTrust.phone()) : fieldvoice.sync.trust.UploadTrust by inner {
        var signed = 0
        override fun signManifest(manifest: fieldvoice.core.model.session.SessionManifest): String = inner.signManifest(manifest).also { signed++ }
    }

    private fun finalizeJws(sid: String): String {
        val body = api.requests.last { it.url.encodedPath.endsWith("/sessions/$sid/finalize") }.body!!.utf8()
        return (FieldVoiceJson.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject)["manifest_jws"]!!
            .let { (it as kotlinx.serialization.json.JsonPrimitive).content }
    }

    @Test fun `finalize sends the JWS made at the seal and signs nothing again`() {
        val sid = phone.record(chunks = 1)
        val m = phone.seal(sid)
        val atSeal = phone.store.signature(SessionId(sid), m)!!
        val trust = CountingTrust()
        assertEquals(SyncOutcome.Done, sync(phone.uploader(api.client(), trust = trust), sid))
        assertEquals(atSeal, finalizeJws(sid))
        assertEquals(0, trust.signed)
        assertEquals(1L, api.manifests[sid]!!.seal!!.seq)
    }

    @Test fun `a Session sealed before signing at seal is signed at finalize, and the JWS is kept`() {
        val old = Phone(signAtSeal = { null })
        try {
            val sid = old.record(chunks = 1)
            val m = old.seal(sid)
            assertNull(old.store.signature(SessionId(sid), m))
            val trust = CountingTrust()
            assertEquals(SyncOutcome.Done, sync(old.uploader(api.client(), trust = trust), sid))
            assertEquals(1, trust.signed)
            assertEquals(finalizeJws(sid), old.store.signature(SessionId(sid), m))
        } finally {
            old.close()
        }
    }

    @Test fun `a JWS from a device key the server no longer holds is replaced once by the current key's`() {
        val stale = fieldvoice.sync.trust.DeviceUploadTrust(fieldvoice.sync.auth.SoftDeviceKey(), TestTrust.pinned())
        val other = Phone(signAtSeal = { stale.signManifest(it) })
        try {
            val sid = other.record(chunks = 1)
            other.seal(sid)
            val trust = CountingTrust()
            assertEquals(SyncOutcome.Done, sync(other.uploader(api.client(), trust = trust), sid))
            assertEquals(1, trust.signed)
            assertEquals(2, api.log.count { it == "POST /sessions/$sid/finalize" })
        } finally {
            other.close()
        }
    }

    @Test fun `without a device key or pinned receipt key, chunks still go up and the commit waits`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        assertIs<SyncOutcome.WaitForSignIn>(sync(phone.uploader(api.client(), trust = null), sid))
        assertEquals(listOf("PUT /sessions/$sid", "PUT /sessions/$sid/chunks/1"), api.log.take(2))
        assertTrue(api.log.none { it.endsWith("/finalize") })
        assertEquals(SessionStatus.UPLOADING, phone.row(sid).status)
    }

    // ---- T5.5: only a verified receipt lets retention delete -------------------------------------

    private fun retention(shredded: MutableList<String>) = Retention(
        phone.repo, phone.store, phone.clock, shredSession = { shredded += it.value },
    )

    @Test fun `a forged receipt acks nothing, so retention deletes nothing`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        api.orgKey = OrgKeyFixture() // a receipt that looks right, signed by a key the phone never pinned
        assertIs<SyncOutcome.Retry>(sync(phone.uploader(api.client()), sid))
        assertNull(phone.row(sid).ackedUtcMs)
        assertNull(phone.row(sid).receiptJws)

        val shredded = mutableListOf<String>()
        phone.clock.advance(30 * RetentionConfig.DAY_MS)
        val r = runBlocking { retention(shredded).run() }
        assertTrue(r.ackedShredded.isEmpty())
        assertTrue(shredded.isEmpty(), "no data key deleted")
        assertTrue(phone.store.dir(SessionId(sid)).manifest.exists())
        assertEquals(SessionStatus.UPLOADING, phone.row(sid).status)
    }

    @Test fun `a verified receipt lets retention shred the Session 24 h later`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        assertEquals(SyncOutcome.Done, sync(phone.uploader(api.client()), sid))
        val shredded = mutableListOf<String>()
        phone.clock.advance(23 * RetentionConfig.HOUR_MS)
        assertTrue(runBlocking { retention(shredded).run() }.ackedShredded.isEmpty())

        phone.clock.advance(2 * RetentionConfig.HOUR_MS)
        assertEquals(listOf(sid), runBlocking { retention(shredded).run() }.ackedShredded)
        assertEquals(listOf(sid), shredded)
        assertTrue(!phone.store.dir(SessionId(sid)).root.exists())
        assertEquals(phone.clock(), phone.row(sid).shreddedUtcMs)
    }
}
