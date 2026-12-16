package fieldvoice.capture.sdk.runtime

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureEvent
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.context.sensors.trail.LocationFix
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.Jcs
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.DeviceKey
import fieldvoice.core.security.MemorySecretStore
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.ChunkStatus
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.ShiftStatus
import fieldvoice.sync.api.ChunkDigest
import fieldvoice.sync.api.FinalizeReceipt
import fieldvoice.sync.api.ReceiptKey
import fieldvoice.sync.api.SignedReceipt
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.trust.DeviceUploadTrust
import fieldvoice.sync.trust.EcJwk
import fieldvoice.sync.trust.Jose
import fieldvoice.sync.trust.ReceiptKeyPins
import fieldvoice.sync.trust.UploadTrust
import fieldvoice.sync.upload.LeaseOwners
import fieldvoice.sync.upload.SessionUploader
import fieldvoice.sync.upload.SyncOutcome
import fieldvoice.sync.upload.UploadIdentity
import fieldvoice.sync.upload.UploadScheduler
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList

private const val BOOT = 4
private const val DEVICE = "0e0c0d6a-4a40-4d3a-9b1c-2a3f8f1f6d11"

/**
 * T2.6 wiring: capture writes its Sessions into the T2.3 Room rows, kicks the uploader per chunk and on
 * the seal, and the uploader reads exactly those rows (here against an accept-everything server).
 */
@RunWith(RobolectricTestRunner::class)
class CaptureRoomUploadTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeTrail : TrailControl {
        override val trail = LocationTrail()
        override val permission = "fine"
        override fun start(mode: LocationMode) = true
        override fun setMode(mode: LocationMode) {}
        override fun stop() {}
    }

    private class NoHost : CaptureHost {
        override fun publish(model: CaptureModel) {}
        override fun wakeLock(on: Boolean, timeoutMs: Long) {}
        override fun stopService() {}
    }

    private class Kicks : UploadScheduler {
        val log = CopyOnWriteArrayList<String>()
        override fun kick(id: String, urgent: Boolean) { log += "kick:$id" }
        override fun kickAll() { log += "all" }
    }

    private val clock = VirtualClock(monoNs = 3 * 60 * MINUTE, boot = BOOT)
    private val store by lazy { SessionFileStore(File(tmp.root, "pkg"), PlaintextFileCipher) }
    private val db by lazy { FieldVoiceDatabase.open(ApplicationProvider.getApplicationContext(), FrameworkSQLiteOpenHelperFactory(), File(tmp.root, "fv.db")) }
    private val repo by lazy { SessionRepository(db, onIllegal = { error(it) }) }
    private val trail = FakeTrail()
    private val kicks = Kicks()
    private lateinit var fixture: FixtureAudioCapture
    private var fixN = 0

    @After fun tearDown() = db.close()

    private val identity = CaptureIdentity(
        tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
        app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
        device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "Google", "Pixel 8", 36, 4096),
        userId = CaptureIdentity.UNENROLLED_USER,
        privacy = PrivacyDefaults.placeholder(),
        locale = "en-US",
    )

    /** Sessions the index asked to cancel on the server (red team). */
    private val cancels = CopyOnWriteArrayList<String>()

    private fun controller(audio: ShortArray): CaptureController {
        fixture = FixtureAudioCapture(clock, audio)
        var drained = 0
        return CaptureController(
            capture = fixture,
            signals = { fixture.signalLog.let { l -> l.subList(drained, l.size).toList().also { drained = l.size } } },
            clock = clock, reducer = CaptureReducer(CaptureParams(), UlidGenerator(clock, Random(3))),
            store = store, cipher = PlaintextFileCipher, trail = trail, host = NoHost(), identity = identity,
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Chicago" },
            index = RoomSessionIndex({ repo }, store, cancelOnServer = { cancels += it }), uploads = kicks,
        )
    }

    private fun CaptureController.play(ms: Int) {
        repeat(ms / 200) {
            fixture.runFor(200)
            if (++fixN % 5 == 0) {
                trail.trail.append(LocationFix(clock.mono(), BOOT, lat = 41.0 + fixN * 1e-5, lon = -87.0, accM = 6.0, fixUtcMs = clock.wallMillis()))
                    ?.let(::onTrailPoint)
            }
            tick()
        }
    }

    private fun row(sid: SessionId) = runBlocking { repo.get(sid.value)!! }
    private fun chunks(sid: SessionId) = runBlocking { repo.chunks(sid.value) }

    @Test fun `a continue moves the row from CLOSING back to RECORDING, and the next close seals it`() {
        val c = controller(TestAudio.sine(48_000, hz = 440.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(400)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = assertIs<CaptureState.Recording>(c.model.value.state)
        c.play(1_000)
        val index = RoomSessionIndex({ repo }, store)
        index.sessionClosing(rec.session, EndReason.END_PHRASE, 20_000)
        assertEquals(SessionStatus.CLOSING, row(rec.session).status)
        index.sessionReopened(rec.session) // repo's onIllegal throws on an illegal move
        assertEquals(SessionStatus.RECORDING, row(rec.session).status)

        c.stopRecording(Trigger.APP_BUTTON)
        val sealed = row(rec.session)
        assertEquals(SessionStatus.SEALED, sealed.status)
        assertEquals(EndReason.BUTTON, sealed.closingReason, "the next close overwrites the old reason")
    }

    @Test fun `a button Session is indexed while recording and sealed in Room, kicking uploads`() {
        val c = controller(TestAudio.sine(80_000, hz = 440.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = assertIs<CaptureState.Recording>(c.model.value.state)
        c.play(62_000)

        val open = row(rec.session)
        assertEquals(SessionStatus.RECORDING, open.status)
        assertEquals(c.model.value.shift!!.id.value, open.shiftId)
        assertEquals(listOf(1, 2), chunks(rec.session).map { it.seq })
        assertTrue(chunks(rec.session).all { it.status == ChunkStatus.ENCODED && it.flacPath == "audio/%04d.flac".format(it.seq) })
        assertEquals(listOf("kick:${rec.session.value}", "kick:${rec.session.value}"), kicks.log, "a kick per encoded chunk")

        c.stopRecording(Trigger.APP_BUTTON)
        val sealed = row(rec.session)
        assertEquals(SessionStatus.SEALED, sealed.status)
        assertEquals(store.manifestSha256(rec.session), sealed.manifestSha256)
        assertEquals(EndReason.BUTTON, sealed.endReason)
        assertEquals(EndReason.BUTTON, sealed.closingReason)
        val m = store.readManifest(rec.session)!!
        assertEquals(m.audio.chunks.map { it.seq to it.sha256 }, chunks(rec.session).map { it.seq to it.sha256 })
        assertEquals(m.audio.chunks.size, sealed.chunkCount)
        assertEquals("kick:${rec.session.value}", kicks.log.last(), "the seal kicks the upload")

        c.stopShift(Trigger.APP_BUTTON)
        assertEquals("all", kicks.log.last(), "shift end hands everything pending on")
        assertEquals(ShiftStatus.ENDED, runBlocking { db.shifts().get(open.shiftId)!! }.status)

        // The uploader reads exactly these rows. The Session was recorded unenrolled: it is adopted first.
        AcceptingServer().use { server ->
            val uploader = SessionUploader(repo, store, { server.client() }, { UploadIdentity("user-1", DEVICE) }, { server.trust() })
            assertEquals(SyncOutcome.Done, runBlocking { uploader.syncOnce(rec.session.value, LeaseOwners.WORKER) })
            assertEquals(SessionStatus.UPLOADED, row(rec.session).status)
            assertEquals((1..m.audio.chunks.size).toList(), server.chunks)
            assertEquals(DEVICE, server.openedDevice)
            assertEquals(DEVICE, store.readManifest(rec.session)!!.device.deviceId)
        }
    }

    @Test fun `cancel recording after the server saw the Session cancels it there too, and not otherwise`() {
        val c = controller(TestAudio.sine(16_000 * 20, hz = 440.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        c.recordNow(Trigger.APP_BUTTON)
        val seen = assertIs<CaptureState.Recording>(c.model.value.state).session
        c.play(2_000)
        runBlocking { check(repo.markServerAcked(seen.value)) } // the in-service uploader opened it
        c.dispatch(CaptureEvent.Discard(clock.mono(), Trigger.APP_BUTTON))
        assertEquals(SessionStatus.TRASHED, row(seen).status)
        assertEquals(listOf(seen.value), cancels)
        assertEquals(fieldvoice.storage.SessionFileStore.Withdrawal.CANCEL, store.withdrawn(seen), "it never uploads again")

        c.play(2_000)
        c.recordNow(Trigger.APP_BUTTON)
        val local = assertIs<CaptureState.Recording>(c.model.value.state).session
        c.play(2_000)
        c.dispatch(CaptureEvent.Discard(clock.mono(), Trigger.APP_BUTTON))
        assertEquals(SessionStatus.TRASHED, row(local).status)
        assertEquals(listOf(seen.value), cancels, "nothing of it left the phone: no DELETE")
        assertEquals(null, store.withdrawn(local))
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `a Session cut by process death, and a package without a row, are reconciled at startup`() {
        val c = controller(TestAudio.sine(40_000, hz = 300.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(34_000) // process death: one chunk indexed, the open part not
        assertEquals(SessionStatus.RECORDING, row(rec.session).status)

        val recovered = SessionCatalog(store).recoverUnsealed(trail.trail)
        // A package from before this build: on disk, no row at all.
        val orphan = SessionId(UlidGenerator(clock, Random(9)).next())
        store.create(store.readOpen(rec.session)!!.copy(sessionId = orphan.value))
        RoomSessionIndex({ repo }, store).reconcile(recovered)

        val r = row(rec.session)
        assertEquals(SessionStatus.SEALED, r.status)
        assertEquals(EndReason.PROCESS_DEATH, r.endReason)
        assertEquals(store.readManifest(rec.session)!!.audio.chunks.size, chunks(rec.session).size)
        assertEquals(SessionStatus.RECORDING, row(orphan).status, "row created; its package is recovered on the next pass")
    }

    /** Accepts every upload (201) and finalizes with a receipt built from the manifest. */
    internal class AcceptingServer : Dispatcher(), AutoCloseable {
        val server = MockWebServer().also { it.dispatcher = this; it.start() }
        val chunks = CopyOnWriteArrayList<Int>()
        @Volatile var openedDevice: String? = null

        // T5.4: an org key that signs receipts, pinned by [trust], and a device key that signs manifests.
        private fun p256() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        private fun es256(pair: java.security.KeyPair, data: ByteArray) =
            Signature.getInstance("SHA256withECDSAinP1363Format").run { initSign(pair.private); update(data); sign() }
        private val org = p256()
        private val orgJwk = (org.public as ECPublicKey).w.let { w ->
            fun c(v: java.math.BigInteger) = Jose.b64(v.toByteArray().dropWhile { it == 0.toByte() }.toByteArray().let { ByteArray(32 - it.size) + it })
            EcJwk(x = c(w.affineX), y = c(w.affineY))
        }
        private val device = p256()
        private val deviceKey = object : DeviceKey {
            override fun publicKeySpki(): ByteArray = device.public.encoded
            override fun attestationChain(): List<ByteArray> = emptyList()
            override fun signEs256(data: ByteArray): ByteArray = es256(device, data)
        }

        fun client() = UploadClient(server.url("/api/v1/"), OkHttpClient(), { "t" })

        fun trust(): UploadTrust =
            DeviceUploadTrust(deviceKey, ReceiptKeyPins(MemorySecretStore()).also { it.pinAtEnrolment(ReceiptKey(orgJwk.thumbprint(), orgJwk)) })

        override fun dispatch(request: RecordedRequest): MockResponse {
            val seg = request.url.pathSegments.drop(2)
            val body = request.body?.utf8() ?: ""
            val session = """{"id":"${seg.getOrNull(1)}","state":"receiving","device_id":"$DEVICE","user_id":"user-1"}"""
            fun ok(code: Int, json: String) = MockResponse.Builder().code(code).body(json).addHeader("Content-Type", "application/json").build()
            fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            return when {
                seg.size == 2 && seg[0] == "sessions" -> {
                    openedDevice = FieldVoiceJson.decodeFromString(SessionOpen.serializer(), body).device.deviceId
                    ok(201, session)
                }
                seg.getOrNull(2) == "chunks" -> {
                    chunks += seg[3].toInt()
                    ok(201, """{"status":"stored","seq":${seg[3]},"sha256":"${sha(request.body!!.toByteArray())}"}""")
                }
                seg.getOrNull(2) == "events" -> ok(201, """{"status":"stored","part":${seg[3]},"sha256":"${"0".repeat(64)}"}""")
                seg.getOrNull(2) == "trail" -> ok(201, """{"status":"stored","batch_id":"${seg[3]}","points":1}""")
                seg.getOrNull(2) == "finalize" -> {
                    val manifest = (FieldVoiceJson.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject)["manifest"]!!
                    val m = FieldVoiceJson.decodeFromJsonElement(SessionManifest.serializer(), manifest)
                    val fields = SignedReceipt(m.sessionId, m.audio.chunks.map { ChunkDigest(it.seq, it.sha256) }, sha(Jcs.canonicalize(manifest)), "2026-12-11T00:00:00Z")
                    val header = buildJsonObject { put("alg", "ES256"); put("typ", DeviceUploadTrust.RECEIPT_TYP); put("kid", orgJwk.thumbprint()) }
                    val jws = Jose.sign(header, Jcs.canonicalize(FieldVoiceJson.encodeToJsonElement(SignedReceipt.serializer(), fields)), false) { es256(org, it) }
                    val receipt = FinalizeReceipt(fields.sessionId, fields.chunks, fields.manifestSha256, fields.storedAt, jws)
                    ok(200, """{"session":$session,"receipt":${FieldVoiceJson.encodeToString(FinalizeReceipt.serializer(), receipt)}}""")
                }
                else -> ok(404, """{"type":"about:blank","title":"nf","status":404,"code":"not_found"}""")
            }
        }

        override fun close() {
            server.close()
            super.close()
        }
    }
}
