package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.PauseReason
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.ClockChangeKind
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.ThermalStatus
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.SessionFileStore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BOOT = 4
private const val MB = 1024L * 1024

/**
 * Red team: the reducer's storage, battery and thermal guards and its clock-change row had no producers,
 * and a failing disk left the mic recording while nothing was saved. These drive the controller's
 * environment inputs with fakes and check the guards now fire.
 */
class EnvironmentGuardsTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeTrail : TrailControl {
        override val trail = LocationTrail()
        override val permission = "fine"
        override fun start(mode: LocationMode) = true
        override fun setMode(mode: LocationMode) {}
        override fun stop() {}
    }

    private class FakeHost : CaptureHost {
        val cues = mutableListOf<Effect>()
        override fun publish(model: CaptureModel) {}
        override fun cue(effect: Effect) { cues += effect }
        override fun wakeLock(on: Boolean, timeoutMs: Long) {}
        override fun stopService() {}
    }

    /** Plaintext, until [full]: then every write of the controller's audio fails like a full disk. */
    private class FlakyDisk : FileCipher by PlaintextFileCipher {
        var full = false
        override fun openAppend(f: File, aad: ByteArray): AppendSink {
            val sink = PlaintextFileCipher.openAppend(f, aad)
            return object : AppendSink by sink {
                override fun write(src: ByteArray, off: Int, len: Int) {
                    if (full) throw IOException("ENOSPC (No space left on device)")
                    sink.write(src, off, len)
                }
            }
        }
    }

    private val clock = VirtualClock(monoNs = 3 * 60 * MINUTE, boot = BOOT)
    private val store by lazy { SessionFileStore(tmp.root, PlaintextFileCipher) }
    private val host = FakeHost()
    private val sealed = mutableMapOf<SessionId, SealResult>()
    private val disk = FlakyDisk()
    private var free: Long? = 10_000 * MB
    private lateinit var fixture: FixtureAudioCapture

    private fun rig(): CaptureController {
        fixture = FixtureAudioCapture(clock, TestAudio.sine(16_000 * 60, hz = 300.0))
        var drained = 0
        val signals = SignalSource {
            val log = fixture.signalLog
            log.subList(drained, log.size).toList().also { drained = log.size }
        }
        return CaptureController(
            capture = fixture, signals = signals, clock = clock,
            reducer = CaptureReducer(CaptureParams(), UlidGenerator(clock, Random(1))),
            store = store, cipher = disk, trail = FakeTrail(), host = host,
            identity = CaptureIdentity(
                tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
                app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
                device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "Google", "Pixel 7a", 36, 4096),
                userId = CaptureIdentity.UNENROLLED_USER,
                privacy = PrivacyDefaults.placeholder(),
            ),
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Chicago" },
            onSealed = { id, r -> sealed[id] = r },
            freeBytes = { free },
        )
    }

    private val CaptureController.state get() = model.value.state

    /** [ms] of audio, or of time alone while the recorder is stopped (the fixture's audio drives the clock). */
    private fun CaptureController.play(ms: Int) = repeat(ms / 200) {
        if (fixture.isRunning) fixture.runFor(200) else clock.advanceMillis(200)
        tick()
    }

    private fun shiftEvents(): List<SessionEvent> =
        store.shiftsDir.listFiles()!!.single().readLines().map { FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it) }

    private fun CaptureController.recording(): CaptureState.Recording {
        startShift(Trigger.APP_BUTTON)
        play(1_000)
        recordNow(Trigger.APP_BUTTON)
        return assertIs<CaptureState.Recording>(state)
    }

    @Test fun `free space read on the heartbeat seals a report at the critical level and pauses`() {
        val c = rig()
        val rec = c.recording()
        c.play(3_000)
        free = 20 * MB // under criticalFreeBytes (30 MB)
        c.play(6_000) // the next check is at most 5 s away
        assertEquals(PauseReason.StorageFull, assertIs<CaptureState.Paused>(c.state).reason)
        assertEquals(EndReason.STORAGE, assertIs<SealResult.Sealed>(sealed[rec.session]).manifest.end.reason)
        assertFalse(fixture.isRunning, "the mic is released while nothing can be saved")
        c.play(6_000)
        assertFalse(fixture.isRunning, "free space is still read while paused, with the mic off")

        free = 500 * MB
        c.play(6_000)
        assertIs<CaptureState.Idle>(c.state)
        assertTrue(fixture.isRunning, "reopened on resume")
    }

    @Test fun `a full disk refuses to start a recording`() {
        val c = rig()
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        free = 50 * MB // under minFreeToRecordBytes, read right before the press
        c.recordNow(Trigger.APP_BUTTON)
        assertEquals(PauseReason.StorageFull, assertIs<CaptureState.Paused>(c.state).reason)
        assertTrue(store.list().isEmpty())
        assertFalse(fixture.isRunning, "not listening while it can't record")
        free = 500 * MB
        c.play(6_000)
        assertIs<CaptureState.Idle>(c.state)
        assertTrue(fixture.isRunning)
    }

    @Test fun `a full disk at shift start refuses the shift`() {
        free = 100 * MB // under minFreeToStartBytes (200 MB)
        val c = rig()
        c.startShift(Trigger.APP_BUTTON)
        assertEquals(CaptureState.Off, c.state)
    }

    @Test fun `critical battery seals the report, and repeats of the same reading are dropped`() {
        val c = rig()
        val rec = c.recording()
        c.battery(50, charging = false, powerSave = false)
        c.battery(50, charging = false, powerSave = false)
        assertIs<CaptureState.Recording>(c.state)
        c.battery(3, charging = false, powerSave = false)
        assertEquals(PauseReason.LowBattery, assertIs<CaptureState.Paused>(c.state).reason)
        assertFalse(fixture.isRunning, "the recorder stops on low battery")
        assertEquals(EndReason.BATTERY, assertIs<SealResult.Sealed>(sealed[rec.session]).manifest.end.reason)
        c.battery(3, charging = true, powerSave = false)
        assertIs<CaptureState.Idle>(c.state)
    }

    @Test fun `thermal emergency seals the report, a severe one only logs`() {
        val c = rig()
        val rec = c.recording()
        c.thermal(ThermalStatus.SEVERE)
        c.thermal(ThermalStatus.SEVERE)
        assertIs<CaptureState.Recording>(c.state)
        c.thermal(ThermalStatus.EMERGENCY)
        assertEquals(PauseReason.Thermal, assertIs<CaptureState.Paused>(c.state).reason)
        assertEquals(EndReason.THERMAL, assertIs<SealResult.Sealed>(sealed[rec.session]).manifest.end.reason)
        val events = store.readEvents(rec.session)
        assertEquals(1, events.count { it.body == EventBody.Thermal(ThermalStatus.SEVERE) }, "logged once")
    }

    @Test fun `an audio write error stops the recorder instead of failing every tick`() {
        val c = rig()
        val rec = c.recording()
        c.play(2_000)
        disk.full = true
        c.play(600)
        val paused = assertIs<CaptureState.Paused>(c.state)
        assertIs<PauseReason.AudioFault>(paused.reason)
        assertFalse(fixture.isRunning, "the mic is off: nothing can be saved")
        assertTrue(rec.session in sealed, "the Session was closed and sealed (or failed) instead of left open")
        assertTrue(shiftEvents().any { (it.body as? EventBody.Error)?.code == "write_failed" })
    }

    @Test fun `an audio write error on a full disk is told as storage`() {
        val c = rig()
        val rec = c.recording()
        c.play(2_000)
        disk.full = true
        free = 1 * MB
        c.play(600)
        assertEquals(PauseReason.StorageFull, assertIs<CaptureState.Paused>(c.state).reason)
        assertTrue(rec.session in sealed)
        assertFalse(fixture.isRunning)
    }

    @Test fun `a clock change is logged with a fresh anchor that carries the latest GNSS time`() {
        val c = rig()
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        val fixUtc = clock.wallMillis() - 3_000 // the phone's clock is 3 s fast
        c.onTrailPoint(TrailPoint(clock.mono().value, BOOT, TrailTier.RAW, 41.0, -87.0, LocationProvider.GPS, fixUtcMs = fixUtc))
        c.clockChanged(ClockChangeKind.TIME_SET)
        c.clockChanged(ClockChangeKind.TIMEZONE)
        c.stopShift(Trigger.APP_BUTTON)
        c.clockChanged(ClockChangeKind.TIME_SET) // after the shift: nothing to log it in
        val events = shiftEvents()
        assertEquals(listOf(ClockChangeKind.TIME_SET, ClockChangeKind.TIMEZONE), events.mapNotNull { (it.body as? EventBody.ClockChange)?.kind })
        val anchors = events.mapNotNull { it.body as? EventBody.ClockAnchor }.filter { it.reason == AnchorReason.CLOCK_CHANGE }
        assertEquals(2, anchors.size)
        assertEquals(fixUtc, anchors.first().gnssUtcMs)
    }

    @Test fun `a fused or mocked fix is not GNSS time`() {
        val c = rig()
        c.startShift(Trigger.APP_BUTTON)
        c.onTrailPoint(TrailPoint(clock.mono().value, BOOT, TrailTier.RAW, 41.0, -87.0, LocationProvider.FUSED, fixUtcMs = 1))
        c.onTrailPoint(TrailPoint(clock.mono().value, BOOT, TrailTier.RAW, 41.0, -87.0, LocationProvider.GPS, fixUtcMs = 2, mock = true))
        c.clockChanged(ClockChangeKind.TIME_SET)
        c.stopShift(Trigger.APP_BUTTON)
        assertNull(shiftEvents().mapNotNull { it.body as? EventBody.ClockAnchor }.single { it.reason == AnchorReason.CLOCK_CHANGE }.gnssUtcMs)
    }
}
