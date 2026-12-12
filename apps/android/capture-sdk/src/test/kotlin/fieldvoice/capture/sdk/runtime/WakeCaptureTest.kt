package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.kws.RingListener
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.SessionFileStore
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.WakeWordEngine
import fieldvoice.wakeword.sherpa.SileroVad
import fieldvoice.wakeword.sherpa.VadBackend
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * T3.2 on the JVM: the wake word starts a Session with its pre-roll, through the real ring, controller,
 * reducer, chunk writer and sealer. The VAD is Silero's decision rule over a loudness "model"; the
 * spotter fires a keyword where the audio holds its marker sample, with a start estimate 1 s early
 * like sherpa's, which the gate's VAD start refines. The real engines are checked on the emulator (`WakeOnDeviceTest`).
 */
class WakeCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    private class LoudnessBackend : VadBackend {
        override fun probability(window: FloatArray) = if (window.map { abs(it) }.average() > 0.05) 0.95f else 0.02f
        override fun reset() {}
        override fun close() {}
    }

    /** Fires the keyword whose marker it hears, if the active set has it, with the start estimate it is given. */
    private class MarkerEngine(private val onsetFrames: Map<Short, Long>) : WakeWordEngine {
        override val id = "marker"; override val modelId = "marker-1"; override val preferredChunkFrames = 640
        override var activeSet: String? = null
        private var sets = emptyMap<String, KeywordSet>()
        private var epoch = 0
        override fun prepare(sets: List<KeywordSet>) { this.sets = sets.associateBy { it.name } }
        override fun activate(setName: String, at: FramePos, epoch: Int) { activeSet = setName; this.epoch = epoch }
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection> {
            val live = sets[activeSet]?.keywords.orEmpty()
            return (0 until frames).mapNotNull { i ->
                val kw: Keyword = MARKERS[pcm[off + i]]?.takeIf { it in live } ?: return@mapNotNull null
                val end = firstFrame + i.toLong() + 1
                Detection(kw, null, id, modelId, epoch, FramePos(onsetFrames.getValue(pcm[off + i])), end)
            }
        }
        override fun reset(at: FramePos) {}
        override fun setThresholdBoost(delta: Float) {}
        override fun close() {}
    }

    private val clock = VirtualClock(monoNs = 7_200_000_000_000, boot = 2)
    private val store by lazy { SessionFileStore(tmp.root, PlaintextFileCipher) }
    private val sealed = mutableMapOf<SessionId, SealResult>()
    private lateinit var fixture: FixtureAudioCapture

    private val trail = object : TrailControl {
        override val trail = LocationTrail()
        override val permission = "fine"
        override fun start(mode: LocationMode) = true
        override fun setMode(mode: LocationMode) {}
        override fun stop() {}
    }
    private val host = object : CaptureHost {
        override fun publish(model: CaptureModel) {}
        override fun wakeLock(on: Boolean, timeoutMs: Long) {}
        override fun stopService() {}
    }
    private val identity = CaptureIdentity(
        tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
        app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
        device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "Google", "Pixel 7a", 36, 4096),
        userId = CaptureIdentity.UNENROLLED_USER,
        privacy = PrivacyDefaults.placeholder(),
        locale = "en-US",
    )

    private fun rig(audio: ShortArray, onsets: Map<Short, Long>): CaptureController {
        fixture = FixtureAudioCapture(clock, audio)
        var drained = 0
        val listener = RingListener(GatedSpotter(MarkerEngine(onsets), SileroVad(LoudnessBackend())))
        return CaptureController(
            capture = fixture,
            signals = SignalSource { fixture.signalLog.let { l -> l.subList(drained, l.size).toList().also { drained = l.size } } },
            clock = clock,
            reducer = CaptureReducer(CaptureParams(vad = true), UlidGenerator(clock, Random(3))),
            store = store, cipher = PlaintextFileCipher, trail = trail, host = host, identity = identity,
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Denver" },
            onSealed = { id, r -> sealed[id] = r },
            listener = listener,
        )
    }

    private fun CaptureController.play(ms: Int) = repeat(ms / 200) { fixture.runFor(200); tick() }

    private fun quiet(ms: Int) = TestAudio.quietNonZero(ms, maxAmplitude = 40)
    private fun speech(ms: Int, marker: Short? = null, markAtMs: Int = 0) =
        ShortArray(TestAudio.frames(ms)) { i ->
            if (marker != null && i == TestAudio.frames(markAtMs)) marker else if (i % 2 == 0) 4_000 else -4_000
        }

    @Test fun `the wake phrase opens a Session within 150 ms of its onset, keeps 250 ms before it, and the end phrase closes it`() {
        // 4 s quiet | 1 s wake phrase (fires at its end) | 4 s report | 1 s end phrase | 6 s quiet (0.7 s to close + the 3 s continue window)
        val wakeOnset = TestAudio.frames(4_000).toLong()
        val endOnset = TestAudio.frames(9_000).toLong()
        val audio = TestAudio.concat(
            quiet(4_000), speech(1_000, WAKE, 990), speech(4_000), speech(1_000, END, 990), quiet(6_000),
        )
        // The engine errs 1 s early, like sherpa's estimate; the VAD's speech start corrects it.
        val c = rig(audio, mapOf(WAKE to wakeOnset - 16_000, END to endOnset - 16_000))

        c.startShift(Trigger.APP_BUTTON)
        c.play(4_800)
        assertIs<CaptureState.Idle>(c.model.value.state, "no wake on quiet")
        c.play(400)
        val rec = assertIs<CaptureState.Recording>(c.model.value.state)
        assertEquals(Trigger.WAKE_WORD, rec.trigger)
        // 13 T3.2: the start is within ±150 ms of the phrase onset, and the pre-roll keeps the onset.
        val startErrMs = (rec.startFrame.value - wakeOnset) * 1_000 / 16_000
        assertTrue(startErrMs in -150..150, "start error $startErrMs ms")
        assertEquals(250, rec.preRollMs)

        c.play(10_800)
        assertIs<CaptureState.Idle>(c.model.value.state, "end phrase + quiet closed it, continue window over")

        val r = assertIs<SealResult.Sealed>(sealed[rec.session])
        val m = r.manifest
        assertEquals(Trigger.WAKE_WORD, m.start.trigger)
        assertEquals(EndReason.END_PHRASE, m.end.reason)
        val keepFrom = rec.startFrame.value - 4_000
        assertEquals(keepFrom, m.audio.chunks.first().startFrame, "pre-roll: start − 250 ms")
        assertTrue(keepFrom < wakeOnset, "the phrase onset is kept")
        val root = store.dir(rec.session).root
        val pcm = m.audio.chunks.flatMap { FlacDecoder.decode(File(root, it.file).readBytes()).pcm16().toList() }.toShortArray()
        assertContentEquals(audio.copyOfRange(keepFrom.toInt(), keepFrom.toInt() + pcm.size), pcm, "the kept audio is the ring's")
        assertTrue(m.end.frame > endOnset, "end after the end phrase")

        val events = store.readEvents(rec.session).map { it.body }
        val wake = events.filterIsInstance<EventBody.Wake>().single()
        assertEquals("marker", wake.engine)
        assertTrue(events.any { it is EventBody.SessionStart })
    }

    @Test fun `a listener that throws turns the wake word off once and buttons still record`() {
        fixture = FixtureAudioCapture(clock, TestAudio.concat(quiet(2_000), speech(3_000)))
        var drained = 0
        var pumps = 0
        val broken = object : fieldvoice.capture.sdk.kws.KeywordListener {
            override val engineId = "broken"; override val modelId = "broken"
            override fun pump(ring: fieldvoice.core.audio.PcmRing, set: fieldvoice.capture.sdk.state.KeywordSetName) =
                if (++pumps == 3) throw UnsatisfiedLinkError("dlopen failed: libsherpa-onnx-jni.so") else emptyList<fieldvoice.wakeword.api.ListenEvent>()
            override fun close() {}
        }
        val c = CaptureController(
            capture = fixture,
            signals = SignalSource { fixture.signalLog.let { l -> l.subList(drained, l.size).toList().also { drained = l.size } } },
            clock = clock, reducer = CaptureReducer(CaptureParams(vad = true), UlidGenerator(clock, Random(4))),
            store = store, cipher = PlaintextFileCipher, trail = trail, host = host, identity = identity,
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Denver" },
            onSealed = { id, r -> sealed[id] = r }, listener = broken,
        )
        c.startShift(Trigger.APP_BUTTON)
        c.play(2_000)
        assertEquals(3, pumps, "not pumped again after it threw")
        c.recordNow(Trigger.APP_BUTTON)
        c.play(1_000)
        c.stopRecording(Trigger.APP_BUTTON)
        assertIs<SealResult.Sealed>(sealed.values.single())
        val errors = store.shiftsDir.listFiles()!!.single().readLines().filter { "kws_failed" in it }
        assertEquals(1, errors.size)
    }

    private companion object {
        const val WAKE: Short = 7_001
        const val END: Short = 7_002
        val MARKERS = mapOf(WAKE to PilotKeywordSets.START, END to PilotKeywordSets.STOP_RECORDING)
    }
}
