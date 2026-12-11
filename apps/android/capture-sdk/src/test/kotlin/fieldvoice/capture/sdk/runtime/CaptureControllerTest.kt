package fieldvoice.capture.sdk.runtime

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.capture.sdk.state.ShiftState
import fieldvoice.capture.sdk.state.SimpleCaptureReducer
import fieldvoice.context.sensors.trail.LocationFix
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.AudioStartException
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.Injection
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.ButtonAction
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.SessionFileStore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

private const val BOOT = 4

/**
 * The T1.7 effect runner end to end on the JVM: `FixtureAudioCapture` + `VirtualClock` drive the real
 * ring, chunk writer, FLAC encoder, event router, location trail and sealer through button presses,
 * and every package that comes out validates against /schemas.
 */
class CaptureControllerTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---- schema helpers --------------------------------------------------------------------------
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

    private fun assertValidPackage(root: File): SessionManifest {
        val text = File(root, "manifest.json").readText()
        assertValid("session-manifest", text)
        assertValid("session-open", File(root, "open.json").readText())
        val m = FieldVoiceJson.decodeFromString(SessionManifest.serializer(), text)
        File(root, "events.jsonl").readLines().forEach { assertValid("session-event", it) }
        File(root, "trail.jsonl").readLines().forEach { assertValid("trail-point", it) }
        listOfNotNull(m.files.events, m.files.trail).forEach {
            val b = File(root, it.name).readBytes()
            assertEquals(it.bytes, b.size.toLong(), it.name)
            assertEquals(it.sha256, sha256(b), it.name)
        }
        assertEquals((1..m.audio.chunks.size).toList(), m.audio.chunks.map { it.seq })
        m.audio.chunks.forEach {
            val b = File(root, it.file).readBytes()
            assertEquals(it.sha256, sha256(b), it.file)
            val d = FlacDecoder.decode(b)
            assertEquals(it.frames, d.info.totalSamples, it.file)
            assertTrue(d.md5Matches, it.file)
        }
        return m
    }

    // ---- fakes -----------------------------------------------------------------------------------
    private class FakeTrail : TrailControl {
        override val trail = LocationTrail()
        override val permission = "fine"
        val calls = mutableListOf<String>()
        var current: LocationMode? = null
        override fun start(mode: LocationMode): Boolean { calls += "start:$mode"; current = mode; return true }
        override fun setMode(mode: LocationMode) { calls += "mode:$mode"; current = mode }
        override fun stop() { calls += "stop"; current = null }
    }

    private class FakeHost : CaptureHost {
        val published = mutableListOf<ShiftState>()
        val wakeLocks = mutableListOf<Boolean>()
        var stopped = 0
        override fun publish(state: ShiftState) { published += state }
        override fun wakeLock(on: Boolean) { wakeLocks += on }
        override fun stopService() { stopped++ }
    }

    // ---- rig -------------------------------------------------------------------------------------
    private val clock = VirtualClock(monoNs = 3 * 60 * MINUTE, boot = BOOT)
    private val store by lazy { SessionFileStore(tmp.root, PlaintextFileCipher) }
    private val trail = FakeTrail()
    private val host = FakeHost()
    private val sealed = mutableMapOf<SessionId, SealResult>()

    private val identity = CaptureIdentity(
        tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
        app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
        device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "Google", "Pixel 7a", 36, 4096),
        userId = CaptureIdentity.UNENROLLED_USER,
        privacy = PrivacyDefaults.placeholder(),
        locale = "en-US",
    )

    private lateinit var cap: AudioCapture
    private lateinit var fixture: FixtureAudioCapture

    private fun controller(capture: AudioCapture, fixtureForSignals: FixtureAudioCapture): CaptureController {
        cap = capture
        var drained = 0
        val signals = SignalSource {
            val log = fixtureForSignals.signalLog
            val out = log.subList(drained, log.size).toList()
            drained = log.size
            out
        }
        return CaptureController(
            capture = capture, signals = signals, clock = clock,
            reducer = SimpleCaptureReducer(UlidGenerator(clock, Random(1))),
            store = store, cipher = PlaintextFileCipher, trail = trail, host = host, identity = identity,
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Chicago" },
            onSealed = { id, r -> sealed[id] = r },
        )
    }

    private fun rig(audio: ShortArray, script: List<Injection> = emptyList()): CaptureController {
        fixture = FixtureAudioCapture(clock, audio, script)
        return controller(fixture, fixture)
    }

    private var fixN = 0

    /**
     * Plays [ms] of audio in 200 ms ticks (5 reads of 640 frames, so positions stay exact), adding a
     * 1 Hz location fix like the fused provider would.
     */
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

    private fun shiftEvents(): List<SessionEvent> {
        val f = store.shiftsDir.listFiles()!!.single()
        return f.readLines().map {
            assertValid("session-event", it)
            FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it)
        }
    }

    // ---- tests -----------------------------------------------------------------------------------

    @Test fun `a button-triggered session is captured and sealed into a valid package`() {
        val audio = TestAudio.concat(TestAudio.sine(70_000, hz = 440.0), TestAudio.quietNonZero(20_000))
        val c = rig(audio)

        c.startShift(Trigger.APP_BUTTON)
        assertIs<ShiftState.Idle>(c.state.value)
        assertTrue(fixture.isRunning)
        assertEquals(listOf("start:IDLE"), trail.calls)
        c.play(3_000)
        assertTrue(store.list().isEmpty(), "idle audio never reaches disk")

        c.recordNow(Trigger.APP_BUTTON)
        val rec = assertIs<ShiftState.Recording>(c.state.value)
        assertEquals(48_000L, rec.startFrame)
        assertEquals(LocationMode.RECORDING, trail.current)
        c.play(65_000)
        c.stopRecording(Trigger.APP_BUTTON)
        assertIs<ShiftState.Idle>(c.state.value)
        assertEquals(LocationMode.IDLE, trail.current)
        assertEquals(listOf(true, false), host.wakeLocks)

        val r = assertIs<SealResult.Sealed>(sealed[rec.session])
        val root = store.dir(rec.session).root
        val m = assertValidPackage(root)
        assertEquals(r.manifest, m)
        assertEquals(Trigger.APP_BUTTON, m.start.trigger)
        assertEquals(EndReason.BUTTON, m.end.reason)
        assertEquals(listOf(1, 2, 3), m.audio.chunks.map { it.seq })
        assertEquals(40_000L, m.audio.chunks.first().startFrame, "500 ms pre-roll kept")
        val kept = m.audio.chunks.sumOf { it.frames }
        assertEquals(m.end.frame - 40_000, kept, "contiguous from keepFrom to the end frame")
        assertEquals(48_000L + 65 * 16_000, m.end.frame)
        val pcm = m.audio.chunks.flatMap { FlacDecoder.decode(File(root, it.file).readBytes()).pcm16().toList() }.toShortArray()
        assertContentEquals(audio.copyOfRange(40_000, 40_000 + pcm.size), pcm, "bit-exact audio")
        assertTrue(m.location!!.trailPoints!! > 0, "trail slice attached")
        assertEquals("fine", m.location!!.permission)

        val events = store.readEvents(rec.session)
        assertEquals("session_start", events.first { it.body !is EventBody.ClockAnchor }.body.wireType)
        assertEquals(listOf(ButtonAction.RECORD, ButtonAction.STOP), events.mapNotNull { (it.body as? EventBody.Button)?.action })
        assertEquals(listOf(1, 2, 3), events.mapNotNull { (it.body as? EventBody.Chunk)?.chunkSeq })
        assertIs<EventBody.End>(events.last { it.body !is EventBody.ClockAnchor && it.body !is EventBody.AudioAnchor }.body)

        // a second press records a second Session in the same shift
        c.recordNow(Trigger.NOTIFICATION)
        val rec2 = assertIs<ShiftState.Recording>(c.state.value)
        assertEquals(rec.shift, rec2.shift)
        c.play(5_000)
        c.stopRecording(Trigger.NOTIFICATION)
        val m2 = assertValidPackage(store.dir(rec2.session).root)
        assertEquals(Trigger.NOTIFICATION, m2.start.trigger)

        c.stopShift(Trigger.APP_BUTTON)
        assertEquals(ShiftState.Off, c.state.value)
        assertFalse(fixture.isRunning)
        assertEquals(listOf("start:IDLE", "mode:RECORDING", "mode:IDLE", "mode:RECORDING", "mode:IDLE", "stop"), trail.calls)
        assertEquals(1, host.stopped)
        assertEquals(ShiftState.Off, host.published.last())
        assertEquals(2, store.list().size)

        val states = shiftEvents().mapNotNull { (it.body as? EventBody.State)?.let { s -> s.from to s.to } }
        assertEquals(listOf("off" to "idle", "idle" to "recording", "recording" to "idle", "idle" to "recording", "recording" to "idle", "idle" to "off"), states)
        assertEquals(
            listOf(rec.session, rec2.session).sortedBy { it.value },
            SessionCatalog(store).sealed().map { SessionId(it.id) }.sortedBy { it.value },
        )
    }

    @Test fun `stop shift while recording through a read error seals with shift_stop across two epochs`() {
        val audio = TestAudio.sine(60_000, hz = 300.0)
        val c = rig(audio, script = listOf(Injection.ReadError(atMs = 20_000, lostMs = 200)))
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.recordNow(Trigger.NOTIFICATION)
        val rec = c.state.value as ShiftState.Recording
        c.play(36_000)
        c.stopShift(Trigger.NOTIFICATION)
        assertEquals(ShiftState.Off, c.state.value)

        val m = assertValidPackage(store.dir(rec.session).root)
        assertEquals(EndReason.SHIFT_STOP, m.end.reason)
        assertEquals(Trigger.NOTIFICATION, m.start.trigger)
        assertEquals(setOf(0, 1), m.audio.chunks.map { it.epoch }.toSet())
        assertEquals(listOf(0, 1), m.audio.routes!!.map { it.epoch })
        assertEquals(1, m.end.epoch)
        val kept = m.audio.chunks.sumOf { it.frames }
        // epoch 0: keepFrom (2 s − 500 ms pre-roll) up to the read error at 20 s; epoch 1: frame 0 to the end
        val epoch0 = TestAudio.frames(20_000) - TestAudio.frames(1_500).toLong()
        assertEquals(epoch0, m.audio.chunks.filter { it.epoch == 0 }.sumOf { it.frames })
        assertEquals(epoch0 + m.end.frame, kept, "nothing lost but the read error itself")
        assertEquals(0L, m.audio.chunks.first { it.epoch == 1 }.startFrame)
        val epochEvents = store.readEvents(rec.session).mapNotNull { it.body as? EventBody.AudioEpochStart }
        assertEquals(EpochReason.READ_ERROR, epochEvents.single().reason)
    }

    @Test fun `after process death the session is recovered by the startup catalog`() {
        val c = rig(TestAudio.sine(40_000, hz = 300.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.state.value as ShiftState.Recording
        c.play(34_000) // one 30 s chunk closed, the second part still open: the process dies here
        val catalog = SessionCatalog(SessionFileStore(tmp.root, PlaintextFileCipher))
        assertTrue(catalog.sealed().isEmpty())

        val r = catalog.recoverUnsealed(trail.trail)
        val sealedNow = assertIs<SealResult.Sealed>(r.getValue(rec.session))
        assertEquals(EndReason.PROCESS_DEATH, sealedNow.manifest.end.reason)
        assertValidPackage(store.dir(rec.session).root)
        assertEquals(listOf(rec.session.value), catalog.sealed().map { it.id })
        assertEquals("process_death", catalog.sealed().single().endReason)
    }

    @Test fun `audio that cannot start ends the shift without a session`() {
        val fx = FixtureAudioCapture(clock, TestAudio.sine(16_000, hz = 300.0))
        fixture = fx
        val failing = object : AudioCapture by fx {
            override fun start(cfg: CaptureConfig, reason: EpochReason) = throw AudioStartException("RECORD_AUDIO not granted")
        }
        val c = controller(failing, fx)
        c.startShift(Trigger.APP_BUTTON)
        assertEquals(ShiftState.Off, c.state.value)
        assertEquals(1, host.stopped)
        assertEquals("stop", trail.calls.last())
        val ev = shiftEvents()
        assertTrue(ev.any { (it.body as? EventBody.Error)?.code == "audio_start_failed" })
        assertEquals("off", (ev.last { it.body is EventBody.State }.body as EventBody.State).to)
        assertTrue(store.list().isEmpty())
    }

    @Test fun `record before the shift starts does nothing but stop the stray service`() {
        val c = rig(TestAudio.sine(16_000, hz = 300.0))
        c.recordNow(Trigger.NOTIFICATION)
        assertEquals(ShiftState.Off, c.state.value)
        assertEquals(1, host.stopped)
        assertFalse(fixture.isRunning)
        assertTrue(store.list().isEmpty())
    }

    @Test fun `periodic clock anchors and durable flushes run on the tick`() {
        val c = rig(TestAudio.sine(16_000 * 130, hz = 300.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(125_000)
        c.stopShift(Trigger.APP_BUTTON)
        val anchors = shiftEvents().mapNotNull { e -> (e.body as? EventBody.ClockAnchor)?.let { e.tMonoNs to it.reason.name } }
        assertEquals(listOf("STATE", "PERIODIC", "PERIODIC"), anchors.map { it.second })
        assertEquals(60 * MonoNanos.PER_SECOND, anchors[1].first - anchors[0].first)
    }
}
