package fieldvoice.sync.upload

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.core.model.Jcs
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.session.AudioSource
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.SessionAudioFinalizer
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.core.telemetry.Metrics
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.Sealer
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.RecordedChunk
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.ShiftEntity
import fieldvoice.storage.db.ShiftStatus
import fieldvoice.sync.api.ChunkDigest
import fieldvoice.sync.api.FinalizeReceipt
import fieldvoice.sync.api.SignedReceipt
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.trust.DeviceUploadTrust
import fieldvoice.sync.trust.Jose
import fieldvoice.sync.trust.OrgKeyFixture
import fieldvoice.sync.trust.TestTrust
import fieldvoice.sync.trust.UploadTrust
import fieldvoice.sync.trust.jwkOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

const val DEVICE = "0e0c0d6a-4a40-4d3a-9b1c-2a3f8f1f6d11"
const val USER = "b5f3c0f6-1111-4c3e-8d6b-7f6a1c2d3e4f"
const val SHIFT = "01JF3Y0A1B2C3D4E5F6G7H8J9K"
const val FRAMES = 480_000L

fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/** Wall clock the test moves by hand (leases are wall-clock, 08 §3.3). */
const val FVE1_TYPE = "application/vnd.fieldvoice.fve1"

class TestClock(start: Long = 1_800_000_000_000) : () -> Long {
    private val t = AtomicLong(start)
    override fun invoke(): Long = t.get()
    fun advance(ms: Long) { t.addAndGet(ms) }
}

/**
 * A phone's storage: Room (framework SQLite under Robolectric) + Session packages on disk (plaintext
 * cipher). [record] opens a Session the way `CaptureController` does (open.json, RECORDING row, chunk
 * files and rows); [seal] seals it with the real [Sealer] and records the seal in Room.
 */
class Phone(
    val root: File = Files.createTempDirectory("fv-upload").toFile(),
    val clock: TestClock = TestClock(),
    cipher: FileCipher = PlaintextFileCipher,
    /** Hardened Sessions (T5.7): the manifest `enc` the key provider would give. */
    encFor: (SessionId) -> SessionManifest.Enc? = { null },
    /** Signs at the seal (red team); the app's is `UploadTrust.signManifest` with the device key. */
    signAtSeal: (SessionManifest) -> String? = { TestTrust.phone().signManifest(it) },
) : AutoCloseable {
    val store = SessionFileStore(File(root, "pkg"), cipher, encFor = encFor, signManifest = signAtSeal, nowUtcMs = clock)
    val db: FieldVoiceDatabase = FieldVoiceDatabase.open(ApplicationProvider.getApplicationContext(), FrameworkSQLiteOpenHelperFactory(), File(root, "fv.db"))
    val repo = SessionRepository(db, clock, onIllegal = { error(it) })
    private val ids = UlidGenerator(System::currentTimeMillis)

    fun open(sid: String, device: String = DEVICE, user: String = USER, urgent: Boolean = false) = SessionOpen(
        schemaVersion = SessionManifest.SCHEMA_VERSION, sessionId = sid, shiftId = SHIFT, purpose = SessionPurpose.REPORT,
        tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
        app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
        device = SessionManifest.Device(device, "Google", "Pixel 8", 36, 4096),
        userId = user, tz = "America/Chicago", boot = 7, createdUtcMs = 1_765_390_000_000L,
        start = SessionManifest.Start(Trigger.APP_BUTTON, 10_000_000_000_000L, 0, 160_000, 500),
        engines = SessionManifest.Engines(SessionManifest.EngineId("none", "none"), SessionManifest.EngineId("none", "none")),
        privacy = PrivacyDefaults.placeholder(), locale = "en-US", urgentHint = urgent.takeIf { it },
        audio = SessionOpen.Audio("flac", 16_000, 1, 16, AudioSource.VOICE_RECOGNITION, 30_000),
        location = SessionOpen.LocationInfo(permission = "fine", servicesOn = true),
    )

    /** Opens a RECORDING Session with [chunks] encoded chunks. */
    fun record(chunks: Int = 2, device: String = DEVICE, user: String = USER, urgent: Boolean = false, sid: String = ids.next()): String {
        val open = open(sid, device, user, urgent)
        store.create(open)
        store.openEventLog(SessionId(sid)).use { log ->
            log.append(open.start.monoNs, 7, EventBody.SessionStart(sid, SHIFT, Trigger.APP_BUTTON, 0, 160_000, 500, SessionPurpose.REPORT))
        }
        runBlocking {
            repo.openShift(
                ShiftEntity(SHIFT, "fieldcrew", user, device, 1_765_390_000_000L, 1, 7, "America/Chicago", ShiftStatus.ACTIVE,
                    lastHeartbeatUtcMs = 1_765_390_000_000L, lastHeartbeatMonoNs = 1),
            )
            repo.createRecording(
                SessionEntity(
                    id = sid, shiftId = SHIFT, toolId = "fieldcrew", purpose = SessionPurpose.REPORT, trigger = Trigger.APP_BUTTON,
                    status = SessionStatus.RECORDING, statusChangedUtcMs = clock(), createdUtcMs = clock(), createdMonoNs = 1,
                    bootCount = 7, epochStart = 0, startFrame = 160_000, urgentHint = urgent, micRoute = "builtin",
                    dirPath = "sessions/$sid",
                ),
            )
        }
        repeat(chunks) { addChunk(sid) }
        return sid
    }

    /** Writes the next chunk's FLAC file and records it ENCODED (what the capture runner does per closed part). */
    fun addChunk(sid: String, record: Boolean = true): Int {
        val audio = store.dir(SessionId(sid)).audio
        val seq = (audio.listFiles().orEmpty().count { it.name.endsWith(".flac") }) + 1
        val bytes = chunkBytes(sid, seq)
        File(audio, "%04d.flac".format(seq)).writeBytes(bytes)
        if (record) runBlocking { repo.recordChunk(sid, chunk(seq, bytes)) }
        return seq
    }

    fun chunkBytes(sid: String, seq: Int) = "fLaC-fake-$sid-$seq".toByteArray() + ByteArray(2048) { (it * seq).toByte() }

    private fun chunk(seq: Int, bytes: ByteArray) =
        RecordedChunk(seq, 0, 160_000 + (seq - 1) * FRAMES, FRAMES, "audio/%04d.flac".format(seq), bytes.size.toLong(), sha256Hex(bytes))

    /** Seals with the real [Sealer] (every chunk file on disk, three trail points), then CLOSING → SEALED in Room. */
    fun seal(sid: String, trail: Int = 3): SessionManifest {
        val finalizer = SessionAudioFinalizer { _, dir ->
            dir.listFiles().orEmpty().filter { it.name.endsWith(".flac") }.sortedBy { it.name }.mapIndexed { i, f ->
                val b = f.readBytes()
                SessionManifest.ChunkEntry(i + 1, "audio/" + f.name, 0, 160_000 + i * FRAMES, FRAMES, b.size.toLong(), sha256Hex(b))
            }
        }
        val points = (0 until trail).map {
            TrailPoint(10_000_000_000_000L + it * 1_000_000_000L, 7, TrailTier.RAW, 39.96 + it * 1e-4, -83.0, LocationProvider.FUSED, accM = 5.0)
        }
        val r = Sealer(store, finalizer, { _, _, _ -> points }).seal(SessionId(sid))
        check(r is SealResult.Sealed) { "seal: $r" }
        runBlocking {
            check(repo.transition(sid, setOf(SessionStatus.RECORDING), SessionStatus.CLOSING))
            check(repo.seal(sid, store.manifestSha256(SessionId(sid))!!))
        }
        return r.manifest
    }

    fun row(sid: String): SessionEntity = runBlocking { repo.get(sid)!! }

    /** A Session the server has committed (UPLOADED), as after [SessionUploader]'s finalize, without the HTTP. */
    fun uploaded(urgent: Boolean = false): String {
        val sid = record(chunks = 1, urgent = urgent)
        seal(sid)
        runBlocking {
            check(repo.transition(sid, setOf(SessionStatus.SEALED), SessionStatus.UPLOADING))
            check(repo.transition(sid, setOf(SessionStatus.UPLOADING), SessionStatus.UPLOADED))
        }
        return sid
    }

    fun uploader(
        api: UploadClient?, identity: UploadIdentity? = UploadIdentity(USER, DEVICE), partBytes: Int = SessionUploader.DEFAULT_EVENTS_PART_BYTES,
        liveEvents: (String) -> ByteArray? = { null }, afterCommit: (String) -> Unit = {},
        trust: UploadTrust? = TestTrust.phone(), metrics: Metrics = Metrics.NONE,
    ) = SessionUploader(repo, store, { api }, { identity }, { trust }, eventsPartBytes = partBytes, nowUtcMs = clock, liveEvents = liveEvents, afterCommit = afterCommit, metrics = metrics)

    override fun close() {
        db.close()
        root.deleteRecursively()
    }
}

/**
 * The T2.4 server's upload semantics, in memory (services/api `sessions.py`): open is idempotent, a seq or
 * part with the same digest is a 200 duplicate and with another a 409, finalize answers 202 with the
 * missing parts (stored chunks whose digest differs from the manifest, and event parts that don't join
 * into its files.events, are deleted first, round-2 contract §4) or 200 with the receipt. [faults] answer before the normal handling, in order.
 */
class FakeApi : Dispatcher() {
    val server = MockWebServer()
    val opens = ConcurrentHashMap<String, String>()
    val chunks = ConcurrentHashMap<String, MutableMap<Int, String>>()
    val parts = ConcurrentHashMap<String, MutableMap<Int, ByteArray>>()
    val trail = ConcurrentHashMap<String, String>()
    val finalized = ConcurrentHashMap<String, Int>()
    /** The last receipt JWS sent for each Session. */
    val receipts = ConcurrentHashMap<String, String>()
    /** Session → `urgent_hint` of its last open (the server upgrades on a repeat with it, T3.6). */
    val urgentOpens = ConcurrentHashMap<String, Boolean>()
    /** Session → the last partial copy of its events (T3.6). */
    val partials = ConcurrentHashMap<String, ByteArray>()
    /** Session → its review bundle JSON once "processed" (T4.2); absent = not ready yet. */
    val results = ConcurrentHashMap<String, String>()
    /** `poll_after_s` of a not-ready bundle. */
    @Volatile var pollAfterS: Int = 10
    /** Device id → the FCM token it registered (T4.2). */
    val pushTokens = ConcurrentHashMap<String, String>()
    /** Session → the draft.json bytes it stored (T5.17). */
    val drafts = ConcurrentHashMap<String, ByteArray>()
    /** Session → the manifest its first finalize carried. */
    val manifests = ConcurrentHashMap<String, SessionManifest>()
    /** Session → seqs that arrived as FVE1 ciphertext (T5.8). */
    val encryptedChunks = ConcurrentHashMap<String, MutableSet<Int>>()
    /** Every phone metrics batch (T5.18), as sent. */
    val metricBatches = CopyOnWriteArrayList<String>()
    /** Sessions cancelled by `DELETE /sessions/{sid}` (red team): their stored parts are gone. */
    val cancelled = ConcurrentHashMap.newKeySet<String>()
    /** Session → the seal seq its discard recorded (round-2 contract §3). */
    val discarded = ConcurrentHashMap<String, Long>()
    /** "METHOD path" of every request, in arrival order. */
    val log = CopyOnWriteArrayList<String>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val faults = CopyOnWriteArrayList<Pair<(RecordedRequest) -> Boolean, (RecordedRequest) -> MockResponse>>()
    /** Signs receipts (T5.4); the phone's default pins [TestTrust.orgKey]. */
    @Volatile var orgKey: OrgKeyFixture = TestTrust.orgKey
    /** Sent with every receipt: the org's rotations, each signed by the key before. */
    @Volatile var endorsements: List<String> = emptyList()
    /** The enrolled device key the manifest signature must verify with, as the API checks it. */
    @Volatile var deviceKey: java.security.PublicKey = TestTrust.deviceKey.pair.public
    /** Overrides the signed receipt's payload (a server bug or a forgery). */
    @Volatile var receiptPayload: ((SignedReceipt) -> SignedReceipt)? = null
    /** Called on every request before it is handled (e.g. to block a worker mid-upload). */
    @Volatile var onRequest: (RecordedRequest) -> Unit = {}

    init {
        server.dispatcher = this
        server.start()
    }

    val base get() = server.url("/api/v1/")

    /** The API's check (services/api `signing.verify_manifest`): a detached ES256 JWS by [deviceKey] over the JCS bytes. */
    private fun manifestSigned(jws: String?, jcs: ByteArray): Boolean {
        val parts = jws?.split('.') ?: return false
        if (parts.size != 3 || parts[1].isNotEmpty()) return false
        return runCatching {
            Jose.verify("${parts[0]}.${Jose.b64(jcs)}.${parts[2]}", jwkOf(deviceKey), DeviceUploadTrust.MANIFEST_TYP)
        }.isSuccess
    }

    fun client(http: OkHttpClient = defaultHttp, token: () -> String? = { "upload-token" }) = UploadClient(base, http, { token() })

    /** The next request matching [match] gets [respond] instead of the normal answer. */
    fun fault(match: (RecordedRequest) -> Boolean, respond: (RecordedRequest) -> MockResponse) {
        faults += match to respond
    }

    fun failNext(pathPart: String, code: Int, problemCode: String = "x", retryAfter: Long? = null) =
        fault({ pathPart in it.url.encodedPath }) {
            json(code, problem(code, problemCode)).let { r -> if (retryAfter != null) r.newBuilder().addHeader("Retry-After", retryAfter).build() else r }
        }

    override fun dispatch(request: RecordedRequest): MockResponse {
        onRequest(request)
        requests += request
        log += "${request.method} ${request.url.encodedPath.removePrefix("/api/v1")}"
        faults.firstOrNull { it.first(request) }?.let { f ->
            faults.remove(f)
            return f.second(request)
        }
        return handle(request)
    }

    /** Stores the chunk as normal, then drops the connection before the answer (a mid-upload disconnect). */
    fun storeThenDisconnect(pathPart: String) = fault({ pathPart in it.url.encodedPath }) { req ->
        handle(req)
        MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
    }

    private fun handle(req: RecordedRequest): MockResponse {
        val seg = req.url.pathSegments.drop(2) // after api/v1
        val body = req.body?.toByteArray() ?: ByteArray(0)
        return when {
            // cancelSession, as the API answers it: 200 while receiving (repeats too), 404 never seen, 409 finalized.
            seg.size == 2 && seg[0] == "sessions" && req.method == "DELETE" -> {
                val sid = seg[1]
                when {
                    finalized.containsKey(sid) -> json(409, problem(409, "invalid_transition"))
                    opens.containsKey(sid) || sid in cancelled -> {
                        cancelled += sid
                        opens.remove(sid); chunks.remove(sid); parts.remove(sid); partials.remove(sid)
                        json(200, """{"status":"cancelled"}""")
                    }
                    else -> json(404, problem(404, "not_found"))
                }
            }
            // discardSession (round-2 contract §3): signature, then manifest checks, then device, then state.
            seg.size == 3 && seg[0] == "sessions" && seg[2] == "discard" && req.method == "POST" -> {
                val sid = seg[1]
                val root = FieldVoiceJson.parseToJsonElement(String(body)) as kotlinx.serialization.json.JsonObject
                if (!manifestSigned(root["manifest_jws"]?.jsonPrimitive?.content, Jcs.canonicalize(root["manifest"]!!))) {
                    return json(422, problem(422, "manifest_signature_invalid"))
                }
                val m = FieldVoiceJson.decodeFromJsonElement(SessionManifest.serializer(), root["manifest"]!!)
                val seal = m.seal
                if (seal == null || m.sessionId != sid || m.userId != USER) return json(422, problem(422, "schema_invalid_fields"))
                if (m.device.deviceId != DEVICE) return json(404, problem(404, "not_found"))
                if (finalized.containsKey(sid)) return json(409, problem(409, "invalid_transition"))
                if (opens.containsKey(sid) || sid in cancelled) {
                    cancelled += sid
                    opens.remove(sid); chunks.remove(sid); parts.remove(sid); partials.remove(sid)
                }
                discarded[sid] = seal.seq
                json(200, """{"status":"discarded"}""")
            }
            // Contract §5: every upload call on a Session this phone cancelled or discarded.
            seg.size >= 2 && seg[0] == "sessions" && seg[1] in cancelled && req.method in setOf("PUT", "POST") ->
                json(409, problem(409, "invalid_transition", "session is abandoned: the worker cancelled it"))
            seg.size == 2 && seg[0] == "sessions" && req.method == "PUT" -> {
                val o = FieldVoiceJson.decodeFromString(SessionOpen.serializer(), String(body))
                if (o.device.deviceId != DEVICE) return json(403, problem(403, "device_not_owned"))
                val first = opens.putIfAbsent(seg[1], o.device.deviceId) == null
                urgentOpens[seg[1]] = o.urgentHint == true
                json(if (first) 201 else 200, session(seg[1]))
            }
            seg.size == 4 && seg[2] == "chunks" -> {
                if (!opens.containsKey(seg[1])) return json(404, problem(404, "not_found"))
                val sha = sha256Hex(body)
                check(req.headers["Repr-Digest"] == "sha-256=:" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body)) + ":")
                val seq = seg[3].toInt()
                val encrypted = req.headers["Content-Type"]?.startsWith(FVE1_TYPE) == true
                if (encrypted) encryptedChunks.getOrPut(seg[1]) { ConcurrentHashMap.newKeySet() } += seq
                val m = chunks.getOrPut(seg[1]) { ConcurrentHashMap() }
                val prev = m.putIfAbsent(seq, sha)
                when {
                    prev == null -> json(201, """{"status":"stored","seq":$seq,"sha256":"$sha","encrypted":$encrypted}""")
                    prev == sha -> json(200, """{"status":"duplicate","seq":$seq,"sha256":"$sha","encrypted":$encrypted}""")
                    else -> json(409, problem(409, "chunk_digest_mismatch"))
                }
            }
            seg.size == 4 && seg[2] == "events" -> {
                if (!opens.containsKey(seg[1])) return json(404, problem(404, "not_found"))
                val part = seg[3].toInt()
                val m = parts.getOrPut(seg[1]) { ConcurrentHashMap() }
                val prev = m.putIfAbsent(part, body)
                val sha = sha256Hex(body)
                when {
                    prev == null -> json(201, """{"status":"stored","part":$part,"sha256":"$sha"}""")
                    prev.contentEquals(body) -> json(200, """{"status":"duplicate","part":$part,"sha256":"$sha"}""")
                    else -> json(409, problem(409, "chunk_digest_mismatch"))
                }
            }
            seg.size == 3 && seg[2] == "partial-events" -> {
                if (!opens.containsKey(seg[1])) return json(404, problem(404, "not_found"))
                if (finalized.containsKey(seg[1])) return json(409, problem(409, "invalid_transition"))
                partials[seg[1]] = body
                json(200, """{"status":"stored","events":${String(body).count { it == '\n' }},"sha256":"${sha256Hex(body)}"}""")
            }
            seg.size == 3 && seg[0] == "sessions" && seg[2] == "draft" && req.method == "PUT" -> {
                if (!opens.containsKey(seg[1])) return json(404, problem(404, "not_found"))
                check(req.headers["Content-Type"]?.startsWith("application/json") == true)
                val listed = manifests[seg[1]]?.files
                if (listed != null && listed.draft?.sha256 != sha256Hex(body)) return json(409, problem(409, "session_conflict"))
                val prev = drafts.putIfAbsent(seg[1], body)
                val sha = sha256Hex(body)
                val words = fieldvoice.core.model.session.SessionDraft.decode(body).words.size
                when {
                    prev == null -> json(201, """{"status":"stored","sha256":"$sha","words":$words}""")
                    prev.contentEquals(body) -> json(200, """{"status":"duplicate","sha256":"$sha","words":$words}""")
                    else -> json(409, problem(409, "chunk_digest_mismatch"))
                }
            }
            seg.size == 4 && seg[0] == "devices" && seg[2] == "trail" -> {
                val n = String(body).count { it == '\n' }
                val prev = trail.putIfAbsent("${seg[1]}/${seg[3]}", sha256Hex(body))
                json(if (prev == null) 201 else 200, """{"status":"${if (prev == null) "stored" else "duplicate"}","batch_id":"${seg[3]}","points":$n}""")
            }
            seg.size == 3 && seg[2] == "finalize" -> {
                val sid = seg[1]
                if (!opens.containsKey(sid)) return json(404, problem(404, "not_found"))
                val root = FieldVoiceJson.parseToJsonElement(String(body)) as kotlinx.serialization.json.JsonObject
                val m = FieldVoiceJson.decodeFromJsonElement(SessionManifest.serializer(), root["manifest"]!!)
                val jcs = Jcs.canonicalize(root["manifest"]!!)
                if (!manifestSigned(root["manifest_jws"]?.jsonPrimitive?.content, jcs)) {
                    return json(422, problem(422, "manifest_signature_invalid"))
                }
                val eventsParts = root["events_parts"].toString().toInt()
                manifests.putIfAbsent(sid, m)
                // Contract §4: the signed manifest is the authority; stored chunks with another digest are dropped.
                chunks[sid]?.let { stored -> for (c in m.audio.chunks) if (stored[c.seq] != null && stored[c.seq] != c.sha256) stored.remove(c.seq) }
                // ...and so are event parts that don't join into its files.events, or lie beyond events_parts.
                parts[sid]?.let { stored ->
                    stored.keys.filter { it > eventsParts }.forEach { stored.remove(it) }
                    if (stored.keys == (1..eventsParts).toSet()) {
                        val joined = (1..eventsParts).fold(ByteArray(0)) { acc, i -> acc + stored.getValue(i) }
                        if (sha256Hex(joined) != m.files.events.sha256) stored.clear()
                    }
                }
                val have = chunks[sid].orEmpty()
                val missing = m.audio.chunks.map { it.seq }.filter { it !in have }
                val missingParts = (1..eventsParts).filter { it !in parts[sid].orEmpty() }
                if (missing.isNotEmpty() || missingParts.isNotEmpty()) {
                    return json(202, """{"session":${session(sid, missing, missingParts)},"receipt":null}""")
                }
                finalized.merge(sid, 1, Int::plus)
                var fields = SignedReceipt(sid, m.audio.chunks.map { ChunkDigest(it.seq, have.getValue(it.seq)) }, sha256Hex(jcs), "2026-12-11T00:00:00Z")
                val jws = orgKey.signReceipt(receiptPayload?.invoke(fields) ?: fields).also { receipts[sid] = it }
                val receipt = FinalizeReceipt(fields.sessionId, fields.chunks, fields.manifestSha256, fields.storedAt, jws, endorsements)
                json(200, """{"session":${session(sid)},"receipt":${FieldVoiceJson.encodeToString(FinalizeReceipt.serializer(), receipt)}}""")
            }
            seg.size == 3 && seg[0] == "sessions" && seg[2] == "result" && req.method == "GET" ->
                json(200, results[seg[1]] ?: """{"session":{"id":"${seg[1]}","state":"queued","poll_after_s":$pollAfterS},"reports":[]}""")
            seg.size == 3 && seg[0] == "devices" && seg[2] == "push-token" && req.method == "PUT" -> {
                val token = (FieldVoiceJson.parseToJsonElement(String(body)) as kotlinx.serialization.json.JsonObject)["fcm_token"]
                pushTokens[seg[1]] = (token as kotlinx.serialization.json.JsonPrimitive).content
                MockResponse.Builder().code(204).build()
            }
            seg.size == 2 && seg[0] == "telemetry" && seg[1] == "metrics" && req.method == "POST" -> {
                check(req.headers["Content-Type"]?.startsWith("application/json") == true)
                metricBatches += String(body)
                json(202, """{"points":${Regex("\"count\"").findAll(String(body)).count()},"forwarded":true}""")
            }
            else -> json(404, problem(404, "not_found"))
        }
    }

    /** The read-slot client (results, push token). */
    fun readClient(http: OkHttpClient = defaultHttp, token: () -> String? = { "read-token" }) =
        fieldvoice.sync.api.ReadClient(base, http, { token() })

    private fun session(sid: String, missing: List<Int> = emptyList(), missingParts: List<Int> = emptyList()) =
        """{"id":"$sid","state":"receiving","device_id":"$DEVICE","user_id":"$USER","missing":$missing,"missing_event_parts":$missingParts}"""

    override fun close() { server.close(); super.close() }

    companion object {
        val defaultHttp: OkHttpClient = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()

        fun json(code: Int, body: String) = MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

        fun problem(status: Int, code: String, detail: String? = null) =
            """{"type":"https://errors.fieldvoice.invalid/$code","title":"$code","status":$status,"code":"$code"""" +
                (detail?.let { ""","detail":"$it"""" } ?: "") + "}"
    }
}
