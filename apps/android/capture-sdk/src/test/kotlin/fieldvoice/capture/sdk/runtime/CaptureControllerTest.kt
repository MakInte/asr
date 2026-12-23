package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.kws.KeywordListener
import fieldvoice.capture.sdk.speech.BusyReason
import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.capture.sdk.speech.SpeechMessage
import fieldvoice.capture.sdk.speech.SpeechScheduler
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.AlertKind
import fieldvoice.capture.sdk.state.CutReport
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.PauseReason
import fieldvoice.context.sensors.trail.LocationFix
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.AudioStartException
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.MicRoute
import fieldvoice.core.model.session.MicCause
import fieldvoice.core.model.session.GapCause
import fieldvoice.core.model.session.RouteReason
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
import fieldvoice.core.model.session.UrgentVia
import fieldvoice.sync.upload.UploadScheduler
import kotlin.test.assertNull
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.PlaintextFileCipher
import java.io.InputStream
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.FileCipher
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
        val published = mutableListOf<CaptureState>()
        val wakeLocks = mutableListOf<Boolean>()
        var stopped = 0
        /** Earcons, speech, haptics and alerts, in order. */
        val cues = mutableListOf<Effect>()
        override fun publish(model: CaptureModel) { published += model.state }
        override fun cue(effect: Effect) { cues += effect }
        override fun wakeLock(on: Boolean, timeoutMs: Long) { wakeLocks += on }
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

    private fun controller(
        capture: AudioCapture, fixtureForSignals: FixtureAudioCapture, params: CaptureParams = CaptureParams(),
        index: SessionIndex = SessionIndex.None, uploads: UploadScheduler = UploadScheduler.None,
        speech: SpeechScheduler? = null, listener: KeywordListener? = null, acks: DispatchAcks = DispatchAcks.None,
    ): CaptureController {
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
            reducer = CaptureReducer(params, UlidGenerator(clock, Random(1))),
            store = store, cipher = PlaintextFileCipher, trail = trail, host = host, identity = identity,
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Chicago" },
            onSealed = { id, r -> sealed[id] = r },
            index = index, uploads = uploads,
            speech = speech, speechOut = speechLog, listener = listener, acks = acks,
        )
    }

    /** What the speech scheduler asked the player to do (T7.8). */
    private val speechCalls = mutableListOf<String>()
    private val speechLog = object : SpeechOut {
        override fun say(id: Long, message: SpeechMessage) { speechCalls += "say:${message.key}#$id" }
        override fun tone(message: SpeechMessage) { speechCalls += "tone:${message.key}" }
        override fun dropped(message: SpeechMessage, reason: String) { speechCalls += "dropped:${message.key}:$reason" }
    }

    private fun rig(
        audio: ShortArray, script: List<Injection> = emptyList(), params: CaptureParams = CaptureParams(),
        route: MicRoute = MicRoute.BuiltIn,
        index: SessionIndex = SessionIndex.None, uploads: UploadScheduler = UploadScheduler.None,
    ): CaptureController {
        fixture = FixtureAudioCapture(clock, audio, script, route = route)
        return controller(fixture, fixture, params, index, uploads)
    }

    /** Rows marked urgent and upload kicks (T3.6). */
    private val markedUrgent = mutableListOf<SessionId>()
    private val kicks = mutableListOf<Pair<String, Boolean>>()
    private val urgentIndex = object : SessionIndex by SessionIndex.None {
        override fun sessionUrgent(id: SessionId) { markedUrgent += id }
    }
    private val kickLog = object : UploadScheduler {
        override fun kick(id: String, urgent: Boolean) { kicks += id to urgent }
        override fun kickAll() {}
    }

    private val CaptureController.state get() = model.value.state
    private val CaptureController.shiftId get() = model.value.shift?.id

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

    /** [ms] of wall time with the recorder stopped (a user pause): the clock runs, ticks fire, no audio. */
    private fun CaptureController.wait(ms: Int) {
        repeat(ms / 250) {
            clock.advanceMillis(250)
            tick()
        }
    }

    private fun spoken() = host.cues.filterIsInstance<Effect.Speak>().map { it.key }

    private fun shiftEvents(): List<SessionEvent> {
        val f = store.shiftsDir.listFiles()!!.single()
        return f.readLines().map {
            assertValid("session-event", it)
            FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it)
        }.also(::assertOrdered)
    }

    /** 08 §9.1 invariant 6: `seq` strictly increasing, time never backwards. */
    private fun assertOrdered(events: List<SessionEvent>) {
        events.zipWithNext().forEach { (a, b) ->
            assertTrue(b.seq > a.seq, "seq ${a.seq} -> ${b.seq}")
            assertTrue(b.tMonoNs >= a.tMonoNs, "time went back: ${a.body.wireType}@${a.tMonoNs} -> ${b.body.wireType}@${b.tMonoNs}")
        }
    }

    // ---- tests -----------------------------------------------------------------------------------

    @Test fun `a button-triggered session is captured and sealed into a valid package`() {
        val audio = TestAudio.concat(TestAudio.sine(70_000, hz = 440.0), TestAudio.quietNonZero(20_000))
        val c = rig(audio)

        c.startShift(Trigger.APP_BUTTON)
        assertIs<CaptureState.Idle>(c.state)
        assertTrue(fixture.isRunning)
        assertEquals(listOf("start:IDLE"), trail.calls)
        c.play(3_000)
        assertTrue(store.list().isEmpty(), "idle audio never reaches disk")

        val shiftId = c.shiftId
        c.recordNow(Trigger.APP_BUTTON)
        val rec = assertIs<CaptureState.Recording>(c.state)
        assertEquals(48_000L, rec.startFrame.value)
        assertEquals(LocationMode.RECORDING, trail.current)
        c.play(65_000)
        c.stopRecording(Trigger.APP_BUTTON)
        assertIs<CaptureState.Idle>(c.state)
        assertEquals(LocationMode.IDLE, trail.current)
        assertEquals(listOf(true, true, false), host.wakeLocks, "recording, sealing, released")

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

        val events = store.readEvents(rec.session).also(::assertOrdered)
        assertEquals("session_start", events.first { it.body !is EventBody.ClockAnchor }.body.wireType)
        assertEquals(listOf(ButtonAction.RECORD, ButtonAction.STOP), events.mapNotNull { (it.body as? EventBody.Button)?.action })
        assertEquals(listOf(1, 2, 3), events.mapNotNull { (it.body as? EventBody.Chunk)?.chunkSeq })
        assertIs<EventBody.End>(events.last { it.body !is EventBody.ClockAnchor && it.body !is EventBody.AudioAnchor }.body)

        // a second press records a second Session in the same shift
        c.recordNow(Trigger.NOTIFICATION)
        val rec2 = assertIs<CaptureState.Recording>(c.state)
        assertEquals(shiftId, c.shiftId)
        c.play(5_000)
        c.stopRecording(Trigger.NOTIFICATION)
        val m2 = assertValidPackage(store.dir(rec2.session).root)
        assertEquals(Trigger.NOTIFICATION, m2.start.trigger)

        c.stopShift(Trigger.APP_BUTTON)
        assertEquals(CaptureState.Off, c.state)
        assertFalse(fixture.isRunning)
        assertEquals(listOf("start:IDLE", "mode:RECORDING", "mode:IDLE", "mode:RECORDING", "mode:IDLE", "stop"), trail.calls)
        assertEquals(1, host.stopped)
        assertEquals(CaptureState.Off, host.published.last())
        assertEquals(2, store.list().size)

        val states = shiftEvents().mapNotNull { (it.body as? EventBody.State)?.let { s -> s.from to s.to } }
        val session = listOf("idle" to "recording", "recording" to "finalizing", "finalizing" to "idle")
        assertEquals(listOf("off" to "starting", "starting" to "idle") + session + session + listOf("idle" to "off"), states)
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
        val rec = c.state as CaptureState.Recording
        c.play(36_000)
        c.stopShift(Trigger.NOTIFICATION)
        assertEquals(CaptureState.Off, c.state)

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
        val rec = c.state as CaptureState.Recording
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

    @Test fun `a hardened package locked at startup is skipped, untouched, and sealed after an unlock (T5_7)`() {
        val c = rig(TestAudio.sine(40_000, hz = 300.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.state as CaptureState.Recording
        c.play(34_000) // the process dies with a part open, the phone locked in a pocket
        var locked = true
        val cipher = object : FileCipher by PlaintextFileCipher {
            override fun openRead(f: File, aad: ByteArray): InputStream =
                if (locked) throw KeyLockedException("locked") else PlaintextFileCipher.openRead(f, aad)
            override fun recoverTruncated(f: File, aad: ByteArray): Long =
                if (locked) throw KeyLockedException("locked") else PlaintextFileCipher.recoverTruncated(f, aad)
        }
        val catalog = SessionCatalog(SessionFileStore(tmp.root, cipher))
        val files = { store.dir(rec.session).root.walkTopDown().filter { it.isFile }.associate { it.name to it.length() } }
        val before = files()
        val errors = mutableListOf<Throwable>()

        val r = catalog.recoverUnsealed(trail.trail) { _, t -> errors += t }
        assertTrue(rec.session !in r, "not Unrecoverable: that would fail the Session")
        assertIs<KeyLockedException>(errors.single())
        assertEquals(before, files())
        assertEquals(0, catalog.releaseSealedParts())

        locked = false
        assertIs<SealResult.Sealed>(catalog.recoverUnsealed(trail.trail).getValue(rec.session))
        assertValidPackage(store.dir(rec.session).root)
    }

    @Test fun `audio that cannot start ends the shift without a session`() {
        val fx = FixtureAudioCapture(clock, TestAudio.sine(16_000, hz = 300.0))
        fixture = fx
        val failing = object : AudioCapture by fx {
            override fun start(cfg: CaptureConfig, reason: EpochReason) = throw AudioStartException("RECORD_AUDIO not granted")
        }
        val c = controller(failing, fx)
        c.startShift(Trigger.APP_BUTTON)
        assertEquals(CaptureState.Off, c.state)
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
        assertEquals(CaptureState.Off, c.state)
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
        // shift log opened, then armed (row 4 ForceClockAnchor), then every 60 s
        assertEquals(listOf("STATE", "STATE", "PERIODIC", "PERIODIC"), anchors.map { it.second })
        assertEquals(60 * MonoNanos.PER_SECOND, anchors[2].first - anchors[1].first)
    }

    @Test fun `the length cap seals the session on a tick and the shift keeps listening`() {
        val c = rig(TestAudio.sine(16_000 * 40, hz = 300.0), params = CaptureParams(maxDurationMs = 20_000))
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.state as CaptureState.Recording
        c.play(19_800)
        assertIs<CaptureState.Recording>(c.state)
        c.play(400)
        assertIs<CaptureState.Idle>(c.state)
        val m = assertValidPackage(store.dir(rec.session).root)
        assertEquals(EndReason.MAX_DURATION, m.end.reason)
        val keptMs = m.audio.chunks.sumOf { it.frames } * 1_000 / 16_000
        assertTrue(keptMs in 20_500L..20_750L, "20 s + 500 ms pre-roll, cut within a tick: $keptMs ms")
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `another app silencing the mic for 5 s seals the report and pauses until it lets go`() {
        val c = rig(
            TestAudio.sine(16_000 * 40, hz = 300.0),
            script = listOf(Injection.ClientSilenced(fromMs = 10_000, toMs = 25_000)),
        )
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.state as CaptureState.Recording
        c.play(14_000) // silenced at 10 s; mic lost after 5 s of it
        val paused = assertIs<CaptureState.Paused>(c.state)
        assertEquals(PauseReason.MicInUseByOtherApp, paused.reason)
        assertEquals(EndReason.MIC_LOST, assertValidPackage(store.dir(rec.session).root).end.reason)
        c.play(10_000) // the other app lets go at 25 s
        assertIs<CaptureState.Idle>(c.state)
        c.stopShift(Trigger.APP_BUTTON)
        val states = shiftEvents().mapNotNull { (it.body as? EventBody.State)?.to }
        // seal-then-pause is one transition: recording → paused (the seal still runs)
        assertEquals(listOf("starting", "idle", "recording", "paused", "idle", "off"), states)
    }

    // ---- interruptions (T3.5): 08 §9.2's call, mic-blocked and BT-drop fixture cases -----------------

    @Test fun `a call seals the report, says nothing during it, and tells the outcome when it ends`() {
        val c = rig(TestAudio.sine(40_000, hz = 300.0), script = listOf(Injection.Call(fromMs = 8_000, toMs = 20_000)))
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.state as CaptureState.Recording
        c.play(7_000) // the call starts at 8 s
        val paused = assertIs<CaptureState.Paused>(c.state)
        assertEquals(PauseReason.PhoneCall, paused.reason)
        assertEquals(CutReport(rec.session, saved = true), paused.cut)
        val m = assertValidPackage(store.dir(rec.session).root)
        assertEquals(EndReason.PHONE_CALL, m.end.reason)
        assertTrue(m.end.frame in (8_000L * 16)..(8_250L * 16), "cut at the call's start: ${m.end.frame}")
        val atCall = host.cues.size
        assertTrue(fixture.isRunning, "the recorder stays open through the call (E1)")
        c.play(10_000) // in the call: its audio is silence, which is not a blocked mic
        assertIs<CaptureState.Paused>(c.state)
        assertEquals(PauseReason.PhoneCall, (c.state as CaptureState.Paused).reason)
        assertEquals(emptyList(), host.cues.drop(atCall).filter { it is Effect.Earcon || it is Effect.Speak }, "nothing audible in a call")
        c.play(2_000) // the call ends at 20 s
        val idle = assertIs<CaptureState.Idle>(c.state)
        assertTrue(idle.refractoryUntil != null, "1 s before the wake word re-arms (E1)")
        assertEquals(listOf("call_report_saved"), host.cues.drop(atCall).filterIsInstance<Effect.Speak>().map { it.key })
        assertTrue(Effect.Earcon(EarconKind.RESUMED) in host.cues.drop(atCall))
        c.recordNow(Trigger.APP_BUTTON)
        assertIs<CaptureState.Recording>(c.state, "records again after the call")
        c.stopShift(Trigger.APP_BUTTON)
        val events = shiftEvents()
        assertEquals(listOf(true, false), events.mapNotNull { (it.body as? EventBody.MicState)?.takeIf { s -> s.cause == MicCause.CALL }?.silenced })
        assertFalse(events.any { (it.body as? EventBody.MicState)?.cause == MicCause.ZERO_RUN }, "the call's silence is no zero run")
        assertEquals(
            listOf("starting", "idle", "recording", "paused", "idle", "recording", "stopping", "off"),
            events.mapNotNull { (it.body as? EventBody.State)?.to },
        )
    }

    @Test fun `a blocked mic pauses with an alert and resumes when audio comes back`() {
        val c = rig(TestAudio.sine(40_000, hz = 300.0), script = listOf(Injection.ZeroRun(fromMs = 5_000, toMs = 15_000)))
        c.startShift(Trigger.APP_BUTTON)
        c.play(9_000) // zeros from 5 s; reported after 3 s of them
        val paused = assertIs<CaptureState.Paused>(c.state)
        assertEquals(PauseReason.MicBlocked, paused.reason)
        assertTrue(Effect.Alert(AlertKind.MIC_BLOCKED) in host.cues)
        assertTrue("mic_blocked" in spoken())
        c.recordNow(Trigger.APP_BUTTON)
        assertIs<CaptureState.Paused>(c.state, "no recording over a blocked mic (row 58)")
        c.play(7_000) // audio is back at 15 s
        assertIs<CaptureState.Idle>(c.state)
        assertTrue(Effect.Alert(AlertKind.MIC_BLOCKED, cancel = true) in host.cues)
        assertEquals("listening_resumed", spoken().last())
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `the system mic toggle silences us with nobody else recording, and is told as blocked`() {
        val c = rig(TestAudio.sine(30_000, hz = 300.0), script = listOf(Injection.ClientSilenced(5_000, 12_000, otherApp = false)))
        c.startShift(Trigger.APP_BUTTON)
        c.play(6_000)
        assertEquals(PauseReason.MicBlocked, assertIs<CaptureState.Paused>(c.state).reason)
        assertTrue("mic_blocked" in spoken() && "mic_in_use" !in spoken())
        c.play(8_000) // the toggle goes off at 12 s
        assertIs<CaptureState.Idle>(c.state)
        assertTrue(Effect.Alert(AlertKind.MIC_BLOCKED, cancel = true) in host.cues)
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `a mic blocked while recording seals what was said and pauses`() {
        val c = rig(TestAudio.sine(40_000, hz = 300.0), script = listOf(Injection.ZeroRun(fromMs = 6_000, toMs = 20_000)))
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.state as CaptureState.Recording
        c.play(10_000) // zeros from 6 s; mic lost after 5 s of them
        assertEquals(PauseReason.MicBlocked, assertIs<CaptureState.Paused>(c.state).reason)
        assertEquals(EndReason.MIC_LOST, assertValidPackage(store.dir(rec.session).root).end.reason)
        assertTrue("mic_lost_saved" in spoken() && "mic_blocked" in spoken())
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `losing the earbud mic mid-report goes on in a new epoch on the phone`() {
        val c = rig(
            TestAudio.sine(30_000, hz = 300.0),
            script = listOf(Injection.RouteChanged(8_000, MicRoute.BuiltIn, RouteReason.DEVICE_REMOVED)),
            route = MicRoute.BluetoothSco(null, "buds"),
        )
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.state as CaptureState.Recording
        c.play(10_000) // the earbud drops at 8 s
        assertIs<CaptureState.Recording>(c.state, "the report is not cut")
        assertEquals(1, c.model.value.shift?.epoch)
        assertTrue("earbud_lost" in spoken())
        c.stopRecording(Trigger.APP_BUTTON)
        val m = assertValidPackage(store.dir(rec.session).root)
        assertEquals(EndReason.BUTTON, m.end.reason)
        assertEquals(1, m.end.epoch)
        assertEquals(setOf(0, 1), m.audio.chunks.map { it.epoch }.toSet(), "chunks from both epochs")
        val events = store.readEvents(rec.session)
        assertTrue(events.any { (it.body as? EventBody.AudioEpochStart)?.let { e -> e.epoch == 1 && e.reason == EpochReason.ROUTE } == true })
        assertTrue(events.any { (it.body as? EventBody.Gap)?.let { g -> g.epoch == 0 && g.cause == GapCause.ROUTE } == true })
        assertTrue(events.any { (it.body as? EventBody.RouteChange)?.let { r -> r.from == "bt_sco" && r.to == "builtin" } == true })
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `the Hazard press records an urgent report whose events and chunks go up as it records`() {
        val c = rig(TestAudio.sine(45_000, hz = 300.0), index = urgentIndex, uploads = kickLog)
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.recordNow(Trigger.APP_BUTTON, urgent = true)
        val rec = assertIs<CaptureState.Recording>(c.state)
        assertTrue(rec.urgentHint)
        assertEquals(true, store.readOpen(rec.session)!!.urgentHint, "open.json says so: the server's placeholder comes with the open")
        assertEquals(listOf(rec.session), markedUrgent)
        assertEquals(rec.session.value to true, kicks.single(), "the upload starts now, not at the first chunk")
        assertEquals("urgent_marked", spoken().last())
        val live = c.liveEvents(rec.session.value)!!
        val types = String(live).lines().filter { it.isNotBlank() }.map { FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it).body.wireType }
        assertTrue("session_start" in types && "urgent_hint" in types, "$types")

        c.play(32_000)
        assertEquals(rec.session.value to true, kicks.last(), "a closed chunk kicks again, urgent")
        c.stopRecording(Trigger.APP_BUTTON)
        assertNull(c.liveEvents(rec.session.value), "the live copy goes with the seal")
        val m = assertValidPackage(store.dir(rec.session).root)
        assertEquals(true, m.urgentHint)
        val events = store.readEvents(rec.session)
        assertEquals(listOf(UrgentVia.BUTTON), events.mapNotNull { (it.body as? EventBody.UrgentHint)?.via })
        assertEquals(listOf(ButtonAction.URGENT, ButtonAction.STOP), events.mapNotNull { (it.body as? EventBody.Button)?.action })
        assertTrue(store.dir(rec.session).events.readBytes().copyOf(live.size).contentEquals(live), "the live copy is the log's head, byte for byte")
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `Mark urgent while recording marks the row once and kicks the upload`() {
        val c = rig(TestAudio.sine(20_000, hz = 300.0), index = urgentIndex, uploads = kickLog)
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = assertIs<CaptureState.Recording>(c.state)
        assertTrue(kicks.isEmpty() && markedUrgent.isEmpty(), "a plain report waits for its first chunk")
        assertEquals(null, store.readOpen(rec.session)!!.urgentHint)
        c.play(1_000)
        c.markUrgent()
        c.markUrgent()
        c.recordNow(Trigger.APP_BUTTON, urgent = true)
        assertEquals(listOf(rec.session), markedUrgent, "once")
        assertEquals(listOf(rec.session.value to true), kicks)
        assertTrue(assertIs<CaptureState.Recording>(c.state).urgentHint)
        c.stopRecording(Trigger.APP_BUTTON)
        assertEquals(true, assertValidPackage(store.dir(rec.session).root).urgentHint, "the sealer reads the hint from the events")
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `a crew alert that comes in during a report is said after it, never over it (T7_8)`() {
        fixture = FixtureAudioCapture(clock, TestAudio.sine(30_000, hz = 300.0), emptyList())
        val c = controller(fixture, fixture, speech = SpeechScheduler())
        c.startShift(Trigger.APP_BUTTON)
        c.play(3_000)
        c.recordNow(Trigger.APP_BUTTON)
        c.offerSpeech(SpeechScheduler.forWatcher("crew_alert", mapOf("line" to "road blocked")))
        c.offerSpeech(SpeechScheduler.forWatcher("fault_ahead", mapOf("line" to "Downed wire, about 500 feet ahead")))
        c.play(2_000)
        assertEquals(listOf("tone:fault_ahead"), speechCalls, "an urgent line only buzzes during a report")
        assertTrue(BusyReason.RECORDING in c.speechBusy())
        c.stopRecording(Trigger.APP_BUTTON)
        c.play(200)
        assertEquals("say:fault_ahead#1", speechCalls.last(), "urgent: right after the report, no 2 s wait")
        c.speechDone(1)
        c.play(1_000)
        assertEquals(2, speechCalls.size, "the crew alert waits 2 s after the report")
        c.play(1_400)
        assertEquals("say:crew_alert#2", speechCalls.last())
        c.speechFailed(2, "focus_denied")
        assertEquals("dropped:crew_alert:failed:focus_denied", speechCalls.last())
        assertTrue(c.speechBusy().isEmpty())
        c.stopShift(Trigger.APP_BUTTON)
    }

    /** Hears what each test queues on its next pump, and notes the set it was asked to listen with. */
    private class ScriptedListener : KeywordListener {
        override val engineId = "scripted"; override val modelId = "scripted"
        val sets = mutableListOf<KeywordSetName>()
        val next = ArrayDeque<ListenEvent>()
        override fun pump(ring: PcmRing, set: KeywordSetName): List<ListenEvent> {
            if (sets.lastOrNull() != set) sets += set
            return next.toList().also { next.clear() }
        }
        override fun close() {}
    }

    private class AckLog : DispatchAcks {
        val calls = mutableListOf<String>()
        override fun spoken(messageId: String) { calls += "spoken:$messageId" }
        override fun acknowledged(messageId: String) { calls += "acked:$messageId" }
    }

    private fun heard(kw: fieldvoice.wakeword.api.Keyword) =
        ListenEvent.Keyword(Detection(kw, null, "scripted", "scripted", 0, FramePos(0), FramePos(1)))

    private fun dispatch(id: String, urgent: Boolean = false) = SpeechScheduler.forWatcher(
        SpeechScheduler.DISPATCH_MESSAGE,
        mapOf(SpeechScheduler.ARG_MESSAGE_ID to id, SpeechScheduler.ARG_URGENT to urgent.toString(), "from" to "Dana", "text" to "Check Elm"),
    )

    @Test fun `got it in the 10 s after a dispatch message is said acknowledges it (T7_17)`() {
        fixture = FixtureAudioCapture(clock, TestAudio.sine(30_000, hz = 300.0), emptyList())
        val listener = ScriptedListener()
        val acks = AckLog()
        val c = controller(fixture, fixture, speech = SpeechScheduler(), listener = listener, acks = acks)
        c.startShift(Trigger.APP_BUTTON)
        c.play(3_000)
        c.offerSpeech(dispatch("msg_1"))
        c.play(200)
        assertEquals("say:dispatch_message#1", speechCalls.last())
        assertEquals(KeywordSetName.IDLE, c.listeningSet, "no window while it plays")
        c.speechDone(1)
        assertEquals(listOf("spoken:msg_1"), acks.calls)
        assertEquals(KeywordSetName.ACK, c.listeningSet)
        c.play(400)
        assertEquals(KeywordSetName.ACK, listener.sets.last())
        listener.next += heard(PilotKeywordSets.COPY_THAT)
        c.play(200)
        assertEquals(listOf("spoken:msg_1", "acked:msg_1"), acks.calls)
        assertEquals(Effect.Earcon(EarconKind.ACK), host.cues.last())
        assertEquals(KeywordSetName.IDLE, c.listeningSet, "one ack closes the window")
        assertIs<CaptureState.Idle>(c.state, "the reducer never saw it")
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `an ack after the window, or after a line that isn't a message, does nothing`() {
        fixture = FixtureAudioCapture(clock, TestAudio.sine(40_000, hz = 300.0), emptyList())
        val listener = ScriptedListener()
        val acks = AckLog()
        val c = controller(fixture, fixture, speech = SpeechScheduler(), listener = listener, acks = acks)
        c.startShift(Trigger.APP_BUTTON)
        c.play(3_000)
        c.offerSpeech(SpeechScheduler.forWatcher("crew_alert", mapOf("line" to "road blocked")))
        c.play(200)
        c.speechDone(1)
        assertEquals(KeywordSetName.IDLE, c.listeningSet)
        c.play(2_200)
        c.offerSpeech(dispatch("msg_2", urgent = true))
        c.play(200)
        assertEquals("say:dispatch_message#2", speechCalls.last())
        c.speechDone(2)
        c.play((CaptureController.ACK_WINDOW_MS + 200).toInt())
        assertEquals(KeywordSetName.IDLE, c.listeningSet, "the window closed")
        listener.next += heard(PilotKeywordSets.GOT_IT)
        c.play(200)
        assertEquals(listOf("spoken:msg_2"), acks.calls)
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `a wake phrase in the window still starts a report`() {
        fixture = FixtureAudioCapture(clock, TestAudio.sine(30_000, hz = 300.0), emptyList())
        val listener = ScriptedListener()
        val acks = AckLog()
        val c = controller(fixture, fixture, speech = SpeechScheduler(), listener = listener, acks = acks)
        c.startShift(Trigger.APP_BUTTON)
        c.play(3_000)
        c.offerSpeech(dispatch("msg_3"))
        c.play(200)
        c.speechDone(1)
        c.play(200)
        listener.next += heard(PilotKeywordSets.START)
        c.play(400)
        assertIs<CaptureState.Recording>(c.state)
        assertEquals(KeywordSetName.RECORDING, c.listeningSet)
        assertEquals(listOf("spoken:msg_3"), acks.calls)
        c.stopRecording(Trigger.APP_BUTTON)
        c.stopShift(Trigger.APP_BUTTON)
    }

    @Test fun `a timed user pause stops the recorder, says how long, and resumes by itself`() {
        val c = rig(TestAudio.sine(30_000, hz = 300.0))
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        c.pause(60_000)
        assertEquals(PauseReason.User(assertIs<CaptureState.Paused>(c.state).resumeAt), (c.state as CaptureState.Paused).reason)
        assertFalse(fixture.isRunning, "the recorder stops: the privacy indicator goes off")
        assertEquals(Effect.Speak("paused_for", mapOf("min" to "1"), verboseOnly = true), host.cues.filterIsInstance<Effect.Speak>().last())
        c.wait(59_750)
        assertIs<CaptureState.Paused>(c.state)
        c.wait(500)
        assertIs<CaptureState.Idle>(c.state)
        assertTrue(fixture.isRunning)
        assertEquals(1, c.model.value.shift?.epoch, "a new epoch after the pause")
        assertEquals("listening_resumed", spoken().last())
        c.pause(null)
        c.resume(Trigger.NOTIFICATION)
        assertIs<CaptureState.Idle>(c.state)
        c.stopShift(Trigger.APP_BUTTON)
    }
}
