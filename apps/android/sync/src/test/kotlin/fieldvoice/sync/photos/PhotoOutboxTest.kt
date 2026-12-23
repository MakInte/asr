package fieldvoice.sync.photos

import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PhotoFiles
import fieldvoice.storage.db.PhotoEntity
import fieldvoice.sync.trust.DeviceUploadTrust
import fieldvoice.sync.trust.Jose
import fieldvoice.sync.trust.TestTrust
import fieldvoice.sync.trust.jwkOf
import fieldvoice.sync.upload.DEVICE
import fieldvoice.sync.upload.FakeApi
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import fieldvoice.sync.api.UploadClient
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T6.10: photos are sealed and queued when taken, sent as `PUT /photos/{id}` with a signed manifest once
 * online, and shredded once the server has them; an after photo pairs with the fault's sent before photo.
 */
@RunWith(RobolectricTestRunner::class)
class PhotoOutboxTest {
    private val phone = Phone()
    private val server = FakePhotos()
    private val shredded = mutableListOf<String>()
    private val files = PhotoFiles(File(phone.root, "photos"), PlaintextFileCipher) { shredded += it }
    private val ids = UlidGenerator(phone.clock)
    private var queued = 0
    private var signedIn = true
    /** Sessions whose open the server hasn't accepted yet (T7.7). */
    private val unopened = mutableSetOf<String>()

    @After fun tearDown() {
        server.close()
        phone.close()
    }

    private val outbox = PhotoOutbox(
        { phone.repo.photos() }, files,
        client = { if (signedIn) UploadClient(server.base, FakeApi.defaultHttp) { "upload-token" } else null },
        trust = { TestTrust.phone() }, deviceId = { DEVICE }, newId = ids::next, nowUtcMs = phone.clock,
        sessionOpened = { it !in unopened }, onQueued = { queued++ },
    )

    private fun take(kind: PhotoKind, flag: String? = FLAG, bytes: ByteArray = jpeg(kind.ordinal)) = runBlocking {
        outbox.add(bytes, kind, flag, takenAtUtcMs = phone.clock(), lat = 41.881, lon = -87.63, accM = 4.5).also { phone.clock.advance(1_000) }
    }

    private fun row(id: String) = runBlocking { phone.repo.photos().get(id)!! }

    @Test fun `a photo is sealed and queued at once, then sent with a manifest the server can verify, then shredded`() {
        val id = take(PhotoKind.BEFORE)
        assertEquals(1, queued)
        assertTrue(files.exists(id))
        assertEquals(PhotoEntity.STATE_PENDING, row(id).state)

        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
        val m = server.manifests.getValue(id)
        assertEquals("before", m["kind"]!!.jsonPrimitive.content)
        assertEquals(FLAG, m["flag_id"]!!.jsonPrimitive.content)
        assertEquals(DEVICE, m["device_id"]!!.jsonPrimitive.content)
        assertEquals("41.881", m["lat"]!!.jsonPrimitive.content)
        assertNull(m["pair_of"])
        assertEquals(PhotoEntity.STATE_SENT, row(id).state)
        assertFalse(files.exists(id))
        assertEquals(listOf(id), shredded)
    }

    @Test fun `an after photo pairs with the fault's sent before photo, and Mark fixed can see it went out`() {
        val before = take(PhotoKind.BEFORE)
        val after = take(PhotoKind.AFTER)
        assertFalse(runBlocking { outbox.hasSentAfter(FLAG) })
        // sendNow sends the queue ahead of it first, so the before photo is on the server when the after pairs.
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendNow(after) })
        assertEquals(before, server.manifests.getValue(after)["pair_of"]!!.jsonPrimitive.content)
        assertEquals(listOf(before, after), server.order)
        assertTrue(runBlocking { outbox.hasSentAfter(FLAG) })
        assertFalse(runBlocking { outbox.hasSentAfter("flt_" + "c".repeat(32)) })
    }

    @Test fun `an after photo with no before photo goes alone`() {
        val after = take(PhotoKind.AFTER)
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendNow(after) })
        assertNull(server.manifests.getValue(after)["pair_of"])
    }

    @Test fun `offline, everything waits in order, the pairing is chosen once and every retry signs the same manifest`() {
        val before = take(PhotoKind.BEFORE)
        val after = take(PhotoKind.AFTER)
        server.down = true
        assertIs<PhotoSend.Retry>(runBlocking { outbox.sendNow(after) })
        // The before photo failed first, so the after photo wasn't tried and hasn't picked its pair yet.
        assertFalse(row(after).pairResolved)
        assertEquals(1, row(before).attempts)
        assertTrue(files.exists(before) && files.exists(after))

        server.down = false
        server.failNextPhoto = 503
        assertIs<PhotoSend.Retry>(runBlocking { outbox.sendPending() })
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
        assertEquals(before, row(after).pairOf)
        assertEquals(PhotoEntity.STATE_SENT, row(after).state)
        assertEquals(0, runBlocking { outbox.pendingCount() })
    }

    @Test fun `a replay of a photo the server already has counts as sent`() {
        val id = take(PhotoKind.DURING)
        server.dropAnswer = true
        assertIs<PhotoSend.Retry>(runBlocking { outbox.sendPending() })
        assertTrue(server.manifests.containsKey(id))
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
        assertEquals(200, server.lastStatus)
    }

    @Test fun `a refused photo is shredded and never holds up the next one`() {
        val bad = take(PhotoKind.BEFORE, flag = UNKNOWN_FLAG)
        val good = take(PhotoKind.BEFORE)
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
        assertEquals(PhotoEntity.STATE_REFUSED, row(bad).state)
        assertEquals("unknown_flag", row(bad).lastError)
        assertFalse(files.exists(bad))
        assertEquals(PhotoEntity.STATE_SENT, row(good).state)
        assertEquals(PhotoSend.Refused("unknown_flag"), runBlocking { outbox.sendNow(bad) })
    }

    @Test fun `signed out, the photos wait and nothing is sent`() {
        val id = take(PhotoKind.BEFORE)
        signedIn = false
        assertEquals(PhotoSend.WaitForSignIn, runBlocking { outbox.sendPending() })
        assertEquals(0, server.requests.size)
        assertTrue(files.exists(id))
        signedIn = true
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
    }

    @Test fun `a drawing goes after its photo with the photo's fault, kind, time and place, and is never the after photo`() {
        val photo = take(PhotoKind.AFTER)
        val drawing = runBlocking { outbox.addDrawing(photo, PNG) }!!
        assertEquals(2, queued)
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
        assertEquals(listOf(photo, drawing), server.order)
        val m = server.manifests.getValue(drawing)
        val p = server.manifests.getValue(photo)
        assertEquals("drawing", m["layer"]!!.jsonPrimitive.content)
        assertEquals(photo, m["drawing_of"]!!.jsonPrimitive.content)
        assertEquals("image/png", m["content_type"]!!.jsonPrimitive.content)
        for (k in listOf("flag_id", "kind", "taken_at_utc_ms", "lat", "lon", "acc_m")) assertEquals(p[k], m[k], k)
        assertNull(m["pair_of"])
        assertFalse(files.exists(drawing))
        // Only a drawing over a photo of this phone.
        assertNull(runBlocking { outbox.addDrawing(drawing, PNG) })
        assertNull(runBlocking { outbox.addDrawing("01JF3Z8Q4K7M2N5P8R1S3T6V9W", PNG) })
    }

    @Test fun `a drawing over a photo the server refused is refused too, and shredded`() {
        val photo = take(PhotoKind.BEFORE, flag = UNKNOWN_FLAG)
        val drawing = runBlocking { outbox.addDrawing(photo, PNG) }!!
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
        assertEquals(PhotoEntity.STATE_REFUSED, row(drawing).state)
        assertFalse(files.exists(drawing))
    }

    @Test fun `a before photo's drawing doesn't stand in for the before photo an after photo pairs with`() {
        val before = take(PhotoKind.BEFORE)
        runBlocking { outbox.addDrawing(before, PNG) }
        val after = take(PhotoKind.AFTER)
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendNow(after) })
        assertEquals(before, server.manifests.getValue(after)["pair_of"]!!.jsonPrimitive.content)
    }

    @Test fun `a photo taken during a recording waits for the server to have the Session, without holding up the rest`() {
        unopened += SID
        val during = runBlocking {
            outbox.add(jpeg(7), PhotoKind.DURING, null, SID, takenAtUtcMs = phone.clock(), lat = 41.9, lon = -87.6, accM = 3.0)
        }.also { phone.clock.advance(1_000) }
        val drawing = runBlocking { outbox.addDrawing(during, PNG)!! }
        val fault = take(PhotoKind.BEFORE)

        val r = runBlocking { outbox.sendPending() }
        assertEquals(PhotoSend.Retry(PhotoOutbox.SESSION_NOT_UPLOADED), r, "the worker comes back for it")
        assertEquals(listOf(fault), server.order, "the fault photo behind it went")
        assertEquals(PhotoEntity.STATE_PENDING, row(during).state)
        assertEquals(0, row(during).attempts, "held, not tried")
        assertEquals(PhotoSend.Retry(PhotoOutbox.SESSION_NOT_UPLOADED), runBlocking { outbox.sendNow(during) })

        unopened -= SID
        assertEquals(PhotoSend.Sent, runBlocking { outbox.sendPending() })
        assertEquals(listOf(fault, during, drawing), server.order)
        val m = server.manifests.getValue(during)
        assertEquals(SID, m["session_id"]!!.jsonPrimitive.content)
        assertNull(m["flag_id"])
        assertEquals("during", m["kind"]!!.jsonPrimitive.content)
        assertEquals("41.9", m["lat"]!!.jsonPrimitive.content, "its own fix")
    }

    @Test fun `a photo needs a fault or a Session and must fit the server's limit`() {
        runCatching { runBlocking { outbox.add(jpeg(0), PhotoKind.BEFORE, null, null, 1, 0.0, 0.0, null) } }
            .let { assertTrue(it.isFailure) }
        runCatching { runBlocking { outbox.add(ByteArray(PhotoOutbox.MAX_BYTES + 1), PhotoKind.BEFORE, FLAG, null, 1, 0.0, 0.0, null) } }
            .let { assertTrue(it.isFailure) }
        assertEquals(0, queued)
    }

    /** `PUT /photos/{id}` as services/api photos.py answers it, for the cases the phone meets. */
    private class FakePhotos : Dispatcher(), AutoCloseable {
        val server = MockWebServer().also { it.dispatcher = this; it.start() }
        val base get() = server.url("/api/v1/")
        val manifests = ConcurrentHashMap<String, JsonObject>()
        val order = CopyOnWriteArrayList<String>()
        val requests = CopyOnWriteArrayList<String>()
        @Volatile var down = false
        @Volatile var failNextPhoto: Int? = null
        @Volatile var dropAnswer = false
        @Volatile var lastStatus = 0

        override fun dispatch(request: RecordedRequest): MockResponse {
            requests += request.url.encodedPath
            if (down) return problem(503, "unavailable")
            failNextPhoto?.let { failNextPhoto = null; return problem(it, "unavailable") }
            val id = request.url.pathSegments.last()
            val jcs = Base64.getUrlDecoder().decode(request.headers["Photo-Manifest"]!!)
            val sig = request.headers["Photo-Signature"]!!.split('.')
            val ok = sig.size == 3 && sig[1].isEmpty() && runCatching {
                Jose.verify("${sig[0]}.${Jose.b64(jcs)}.${sig[2]}", jwkOf(TestTrust.deviceKey.pair.public), DeviceUploadTrust.PHOTO_TYP)
            }.isSuccess
            if (!ok) return problem(422, "manifest_signature_invalid")
            val m = FieldVoiceJson.parseToJsonElement(String(jcs)).jsonObject
            val body = request.body!!.toByteArray()
            if (m["photo_id"]!!.jsonPrimitive.content != id || m["sha256"]!!.jsonPrimitive.content != PhotoManifest.sha256Hex(body)) {
                return problem(422, "manifest_mismatch")
            }
            if (m["flag_id"]?.jsonPrimitive?.content == UNKNOWN_FLAG) return problem(422, "unknown_flag")
            m["drawing_of"]?.jsonPrimitive?.content?.let { d ->
                val b = manifests[d]
                if (m["layer"]!!.jsonPrimitive.content != "drawing" || m["content_type"]!!.jsonPrimitive.content != "image/png" ||
                    b == null || b["layer"]!!.jsonPrimitive.content != "photo" || b["flag_id"] != m["flag_id"]) return problem(422, "invalid_drawing")
            }
            m["pair_of"]?.jsonPrimitive?.content?.let { p ->
                val b = manifests[p]
                if (b == null || b["kind"]!!.jsonPrimitive.content != "before" || b["layer"]!!.jsonPrimitive.content != "photo" ||
                    b["flag_id"] != m["flag_id"]) return problem(422, "invalid_pair")
            }
            val status = when (manifests[id]) {
                null -> 201.also { manifests[id] = m; order += id }
                m -> 200
                else -> return problem(409, "photo_exists")
            }
            lastStatus = status
            if (dropAnswer) { dropAnswer = false; return problem(503, "unavailable") }
            return MockResponse.Builder().code(status).addHeader("Content-Type", "application/json").body(
                """{"id":"$id","flag_id":${m["flag_id"]},"kind":${m["kind"]},"layer":"photo","pair_of":${m["pair_of"]},""" +
                    """"sha256":${m["sha256"]},"size":${body.size},"taken_at":"2026-12-21T12:00:00+00:00","trail_check":"no_trail"}""",
            ).build()
        }

        private fun problem(status: Int, code: String) = MockResponse.Builder().code(status)
            .addHeader("Content-Type", "application/problem+json")
            .body("""{"type":"about:blank","title":"x","status":$status,"code":"$code"}""").build()

        override fun close() = server.close()
    }

    companion object {
        val FLAG = "flt_" + "a".repeat(32)
        val UNKNOWN_FLAG = "flt_" + "f".repeat(32)
        const val SID = "01J0000000000000000000SESS"

        val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0)

        fun jpeg(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte(), 9, 9, 0xFF.toByte(), 0xD9.toByte())
    }
}
