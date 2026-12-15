package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.kws.KeywordListener
import fieldvoice.capture.sdk.kws.RingListener
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.SessionManifest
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
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/**
 * A JVM capture rig with keyword markers: the real ring, controller, reducer, chunk writer and sealer,
 * over [FixtureAudioCapture]. The VAD is Silero's decision rule over a loudness "model"; the spotter
 * fires a keyword where the audio holds its marker sample (if the active set has it), with the start
 * estimate [onset] gives it (default: 1 s early, like sherpa's). The real engines run on the emulator.
 */
class MarkerRig(
    root: File,
    val audio: ShortArray,
    params: CaptureParams = CaptureParams(vad = true),
    onset: (marker: Short, endFrame: Long) -> Long = { _, end -> end - 16_000 },
    seed: Int = 3,
    listener: KeywordListener? = null,
) {
    val clock = VirtualClock(monoNs = 7_200_000_000_000, boot = 2)
    val store = SessionFileStore(root, PlaintextFileCipher)
    val sealed = mutableMapOf<SessionId, SealResult>()
    val cues = mutableListOf<Pair<Long, fieldvoice.capture.sdk.state.Effect>>()
    val fixture = FixtureAudioCapture(clock, audio)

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
        override fun cue(effect: fieldvoice.capture.sdk.state.Effect) { cues += fixture.ring.writePos().value to effect }
    }

    private var drained = 0
    val controller = CaptureController(
        capture = fixture,
        signals = SignalSource { fixture.signalLog.let { l -> l.subList(drained, l.size).toList().also { drained = l.size } } },
        clock = clock,
        reducer = CaptureReducer(params, UlidGenerator(clock, Random(seed))),
        store = store, cipher = PlaintextFileCipher, trail = trail, host = host, identity = IDENTITY,
        flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Denver" },
        onSealed = { id, r -> sealed[id] = r },
        listener = listener ?: RingListener(GatedSpotter(MarkerEngine(onset), SileroVad(LoudnessBackend()))),
    )

    /** Plays [ms] of the fixture in 200 ms reads, with a heartbeat after each. */
    fun play(ms: Int) = repeat(ms / 200) { fixture.runFor(200); controller.tick() }

    /** The kept PCM of a sealed Session, chunk after chunk. */
    fun keptPcm(id: SessionId): ShortArray {
        val m = (sealed.getValue(id) as SealResult.Sealed).manifest
        val root = store.dir(id).root
        return m.audio.chunks.flatMap { FlacDecoder.decode(File(root, it.file).readBytes()).pcm16().toList() }.toShortArray()
    }

    class LoudnessBackend : VadBackend {
        override fun probability(window: FloatArray) = if (window.map { abs(it) }.average() > 0.05) 0.95f else 0.02f
        override fun reset() {}
        override fun close() {}
    }

    class MarkerEngine(private val onset: (Short, Long) -> Long) : WakeWordEngine {
        override val id = "marker"; override val modelId = "marker-1"; override val preferredChunkFrames = 640
        override var activeSet: String? = null
        private var sets = emptyMap<String, KeywordSet>()
        private var epoch = 0
        override fun prepare(sets: List<KeywordSet>) { this.sets = sets.associateBy { it.name } }
        override fun activate(setName: String, at: FramePos, epoch: Int) { activeSet = setName; this.epoch = epoch }
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection> {
            val live = sets[activeSet]?.keywords.orEmpty()
            return (0 until frames).mapNotNull { i ->
                val marker = pcm[off + i]
                val kw: Keyword = MARKERS[marker]?.takeIf { it in live } ?: return@mapNotNull null
                val end = firstFrame + i.toLong() + 1
                Detection(kw, null, id, modelId, epoch, FramePos(onset(marker, end.value)), end)
            }
        }
        override fun reset(at: FramePos) {}
        override fun setThresholdBoost(delta: Float) {}
        override fun close() {}
    }

    companion object {
        const val WAKE: Short = 7_001
        const val END: Short = 7_002
        const val CONTINUE: Short = 7_003
        val MARKERS = mapOf(WAKE to PilotKeywordSets.START, END to PilotKeywordSets.STOP_RECORDING, CONTINUE to PilotKeywordSets.CONTINUE)

        val IDENTITY = CaptureIdentity(
            tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
            app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
            device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "Google", "Pixel 7a", 36, 4096),
            userId = CaptureIdentity.UNENROLLED_USER,
            privacy = PrivacyDefaults.placeholder(),
            locale = "en-US",
        )

        fun quiet(ms: Int) = TestAudio.quietNonZero(ms, maxAmplitude = 40)

        /** A loud square wave ("speech"), with [marker] at [markAtMs] if given. */
        fun speech(ms: Int, marker: Short? = null, markAtMs: Int = 0) =
            ShortArray(TestAudio.frames(ms)) { i ->
                if (marker != null && i == TestAudio.frames(markAtMs)) marker else if (i % 2 == 0) 4_000 else -4_000
            }
    }
}
