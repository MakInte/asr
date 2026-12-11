@file:OptIn(RecordingAuthority::class)

package fieldvoice.capture.sdk.session

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.context.sensors.trail.LocationFix
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.context.sensors.trail.TrailConfig.Companion.SECOND
import fieldvoice.core.audio.AudioEvents
import fieldvoice.core.audio.RecordingAuthority
import fieldvoice.core.audio.RecordingSession
import fieldvoice.core.audio.chunk.ChunkEncoder
import fieldvoice.core.audio.chunk.PcmChunkWriter
import fieldvoice.core.audio.chunk.SessionAudioWriter
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.Injection
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.AudioSource
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.EventRouter
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.Sealer
import fieldvoice.storage.SessionFileStore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

private const val SID = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"
private const val SHIFT = "01JF3Y0A1B2C3D4E5F6G7H8J9K"
private const val BOOT = 3

/**
 * A whole Session driven by `FixtureAudioCapture` through the real chunk writer, encoder, event router,
 * location trail and sealer; every file of the package validates against /schemas and the manifest
 * matches the bytes on disk (T1.6).
 */
class SessionPackageFixtureTest {
    @get:Rule val tmp = TemporaryFolder()

    private val mapper = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val schemaDir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val schemas = HashMap<String, JsonSchema>()

    private fun assertValid(name: String, json: String) {
        val s = schemas.getOrPut(name) { factory.getSchema(File(schemaDir, "$name.schema.json").readText()) }
        val errors = s.validate(mapper.readTree(json))
        if (errors.isNotEmpty()) fail("$name invalid: $errors\n$json")
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private val id = SessionId(SID)
    private val clock = VirtualClock(monoNs = 3 * 60 * MINUTE, boot = BOOT) // 3 h after boot
    private val audio = TestAudio.concat(TestAudio.sine(40_000, hz = 300.0), TestAudio.quietNonZero(35_000)) // 75 s
    private val cap = FixtureAudioCapture(clock, audio, script = listOf(Injection.ReadError(atMs = 40_000, lostMs = 100)))
    private val store by lazy { SessionFileStore(tmp.root, PlaintextFileCipher) }
    private val trail = LocationTrail()
    private var drained = 0

    private fun open(startMono: Long, epoch: Int, frame: Long) = SessionOpen(
        schemaVersion = SessionManifest.SCHEMA_VERSION, sessionId = SID, shiftId = SHIFT, purpose = SessionPurpose.REPORT,
        tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
        app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
        device = SessionManifest.Device("dev_7Q2", "Google", "Pixel 7a", 36, 4096),
        userId = "usr_41", tz = "America/Chicago", boot = BOOT, createdUtcMs = clock.wallMillis(),
        start = SessionManifest.Start(Trigger.APP_BUTTON, startMono, epoch, frame, 500),
        engines = SessionManifest.Engines(SessionManifest.EngineId("sherpa-kws", "kws-zipformer-gigaspeech-3.3M"), SessionManifest.EngineId("none", "none")),
        privacy = PrivacyDefaults.placeholder(), locale = "en-US",
        audio = SessionOpen.Audio("flac", 16_000, 1, 16, AudioSource.VOICE_RECOGNITION, 30_000, routes = listOf(SessionManifest.Route(epoch, "builtin"))),
        location = SessionOpen.LocationInfo("fine", true),
    )

    private fun fix(tMono: Long, boot: Int = BOOT, n: Int = 0) =
        LocationFix(MonoNanos(tMono), boot, lat = 41.0 + n * 1e-4, lon = -87.0, accM = 5.0, fixUtcMs = 1_765_000_000_000L + n)

    /** Routes the capture's new signals into the logs, as the service will (T1.7). */
    private fun drain(router: EventRouter) {
        while (drained < cap.signalLog.size) {
            val s = cap.signalLog[drained++]
            AudioEvents.bodies(s).forEach { router.emit(s.at.value, clock.bootCount(), it) }
        }
    }

    private data class Run(val router: EventRouter, val startMono: Long, val endEpoch: Int, val endFrame: Long)

    /** Records the whole fixture; [die] = stop before `finish` and the end event (process death). */
    private fun runSession(die: Boolean): Run {
        // trail before the Session: an earlier boot, then this boot 100 / 80 / 10 min back
        trail.append(fix(50 * MINUTE, boot = BOOT - 1))
        val now = clock.mono().value
        listOf(100, 80, 10).forEachIndexed { i, m -> trail.append(fix(now - m * MINUTE, n = i + 1)) }

        val router = EventRouter(store.openShiftLog(ShiftId(SHIFT)))
        cap.start()
        cap.runFor(3_000)
        drain(router)

        val epoch0 = cap.epoch.value!!
        val startFrame = cap.ring.writePos().value
        val startMono = clock.mono().value
        val dir = store.create(open(startMono, epoch0.index, startFrame))
        router.attachSession(store.openEventLog(id))
        router.emit(startMono, BOOT, EventBody.ClockAnchor(clock.wallMillis(), "America/Chicago", AnchorReason.SESSION_OPEN), clock.wallMillis())
        router.emit(startMono, BOOT, EventBody.SessionStart(SID, SHIFT, Trigger.APP_BUTTON, epoch0.index, startFrame, 500))

        val s0 = RecordingSession.open(id, epoch0, FramePos(startFrame), preRollMs = 500)
        val writer = SessionAudioWriter(cap.ring, s0, PcmChunkWriter(id, dir.audio, PlaintextFileCipher))
        val encoder = ChunkEncoder(id, dir.audio, PlaintextFileCipher, JvmFlacEncoder())
        var t = 0
        while (!cap.isAtEnd) {
            cap.runFor(1_000)
            t++
            drain(router)
            trail.append(fix(clock.mono().value, n = 10 + t))?.let { router.emit(it.tMonoNs, BOOT, EventBody.Location(it.lat, it.lon, it.provider, accM = it.accM)) }
            val r = writer.pump()
            r.closed.forEach { router.emit(clock.mono().value, BOOT, encoder.encode(it).toEvent()) }
            if (r.stopped == SessionAudioWriter.Stop.EPOCH_ENDED) {
                drain(router)
                writer.continueWith(RecordingSession.open(id, cap.epoch.value!!, FramePos(0), preRollMs = 0))
                    ?.let { router.emit(clock.mono().value, BOOT, encoder.encode(it).toEvent()) }
            }
            if (die && t == 60) break
        }
        val endEpoch = cap.epoch.value!!.index
        val endFrame = cap.ring.writePos().value
        if (!die) {
            writer.finish(endFrame).closed.forEach { router.emit(clock.mono().value, BOOT, encoder.encode(it).toEvent()) }
            router.emit(clock.mono().value, BOOT, EventBody.End(EndReason.BUTTON, endEpoch, endFrame))
        }
        cap.stop()
        trail.append(fix(clock.mono().value + 10 * SECOND, n = 999)) // after the end: not in the slice
        return Run(router, startMono, endEpoch, endFrame)
    }

    /** Validates every file and every manifest ref; returns the manifest. */
    private fun assertValidPackage(root: File): SessionManifest {
        val manifestText = File(root, "manifest.json").readText()
        assertValid("session-manifest", manifestText)
        assertValid("session-open", File(root, "open.json").readText())
        val m = FieldVoiceJson.decodeFromString(SessionManifest.serializer(), manifestText)
        var last = -1L
        File(root, "events.jsonl").readText().split('\n').dropLast(1).forEach {
            assertValid("session-event", it)
            val seq = mapper.readTree(it)["seq"].asLong()
            assertTrue(seq > last, "seq $seq after $last")
            last = seq
        }
        File(root, "trail.jsonl").readText().split('\n').dropLast(1).forEach { assertValid("trail-point", it) }
        listOfNotNull(m.files.events, m.files.trail).forEach {
            val b = File(root, it.name).readBytes()
            assertEquals(it.bytes, b.size.toLong(), it.name)
            assertEquals(it.sha256, sha256(b), it.name)
            assertEquals(it.lines, b.count { x -> x == '\n'.code.toByte() }, it.name)
        }
        m.audio.chunks.forEach {
            val b = File(root, it.file).readBytes()
            assertEquals(it.bytes, b.size.toLong(), it.file)
            assertEquals(it.sha256, sha256(b), it.file)
            val d = FlacDecoder.decode(b)
            assertEquals(it.frames, d.info.totalSamples, it.file)
            assertTrue(d.md5Matches, it.file)
        }
        return m
    }

    private fun sealer() = Sealer(store, ChunkAudioFinalizer(PlaintextFileCipher, JvmFlacEncoder()), LocationTrailSlices(trail))

    @Test fun `a fixture session seals into a valid package`() {
        val run = runSession(die = false)
        val log = run.router.detachSession()
        val r = sealer().seal(id, log)
        assertIs<SealResult.Sealed>(r)
        val root = store.dir(id).root
        val m = assertValidPackage(root)
        assertEquals(r.manifest, m)

        assertEquals(listOf(1, 2, 3, 4), m.audio.chunks.map { it.seq })
        assertEquals(listOf(0, 0, 1, 1), m.audio.chunks.map { it.epoch })
        assertEquals(40_000L, m.audio.chunks.first().startFrame, "pre-roll kept")
        assertEquals(listOf(0, 1), m.audio.routes!!.map { it.epoch })
        assertEquals(SessionManifest.End(EndReason.BUTTON, m.end.monoNs, run.endEpoch, run.endFrame), m.end)
        assertEquals(m.audio.chunks.sumOf { it.frames }, audio.size.toLong() - 40_000 - TestAudio.frames(100))

        // decoded audio = the fixture after the pre-roll start (minus the 100 ms lost at the read error)
        val decoded = m.audio.chunks.map { FlacDecoder.decode(File(root, it.file).readBytes()).pcm16() }
        assertContentEquals(audio.copyOfRange(40_000, 40_000 + decoded[0].size), decoded[0])

        // the session log has the chunk events the capture emitted (no duplicates from the sealer)
        val events = store.readEvents(id)
        assertEquals(listOf(1, 2, 3, 4), events.mapNotNull { (it.body as? EventBody.Chunk)?.chunkSeq })
        assertEquals(EventBody.End(EndReason.BUTTON, run.endEpoch, run.endFrame), events.last().body)
        assertTrue(events.any { it.body is EventBody.AudioEpochStart && (it.body as EventBody.AudioEpochStart).epoch == 1 })

        // trail: this boot, [start − 90 min, end]: the 80 and 10 min fixes + the recording; not 100 min, not the old boot, not after
        val pts = File(root, "trail.jsonl").readLines().map { FieldVoiceJson.decodeFromString(TrailPoint.serializer(), it) }
        assertTrue(pts.all { it.boot == BOOT && it.tMonoNs in (run.startMono - 90 * MINUTE)..m.end.monoNs })
        assertEquals(run.startMono - 3 * SECOND - 80 * MINUTE, pts.first().tMonoNs)
        assertEquals(m.location?.trailPoints, pts.size)
        assertEquals(run.startMono - 90 * MINUTE, m.location?.trailFromMonoNs)

        // shift log: everything, incl. what happened before the session
        val shiftLines = File(store.shiftsDir, "$SHIFT.jsonl").readLines()
        shiftLines.forEach { assertValid("session-event", it) }
        assertTrue(shiftLines.size > events.size)

        val again = sealer().seal(id)
        assertIs<SealResult.Sealed>(again)
        assertTrue(again.alreadySealed)
    }

    @Test fun `after process death the session is recovered and sealed`() {
        val run = runSession(die = true)
        val root = store.dir(id).root
        // the process dies: no finish, no end, logs never closed; the last line is torn
        File(root, "events.jsonl").appendBytes("""{"v":1,"seq":99999,"t_mono""".toByteArray())

        val fresh = Sealer(
            SessionFileStore(tmp.root, PlaintextFileCipher),
            ChunkAudioFinalizer(PlaintextFileCipher, JvmFlacEncoder()),
            LocationTrailSlices(trail),
        )
        val r = fresh.recover(id)
        assertIs<SealResult.Sealed>(r)
        val m = assertValidPackage(root)
        assertEquals(EndReason.PROCESS_DEATH, m.end.reason)
        assertEquals(run.endEpoch, m.end.epoch)
        val last = m.audio.chunks.last()
        assertEquals(last.startFrame + last.frames, m.end.frame)
        assertTrue(m.end.frame <= run.endFrame)
        assertEquals(listOf(1, 2, 3), m.audio.chunks.map { it.seq }, "part 3 was open at death")
        val chunkEvents = store.readEvents(id).mapNotNull { (it.body as? EventBody.Chunk)?.chunkSeq }
        assertEquals(listOf(1, 2, 3), chunkEvents.sorted(), "the recovered part got its chunk event")
        assertEquals(chunkEvents.size, chunkEvents.toSet().size)
        assertTrue(fresh.verify(id))
    }
}
