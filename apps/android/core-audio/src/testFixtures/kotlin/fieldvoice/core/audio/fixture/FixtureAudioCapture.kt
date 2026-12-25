package fieldvoice.core.audio.fixture

import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.AudioSignal
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.CaptureEngine
import fieldvoice.core.audio.MicRoute
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.RouteReason
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.LockSupport

/** Timed injections for [FixtureAudioCapture], in milliseconds of fixture audio. */
sealed interface Injection {
    /** The mic delivers exact zeros in [fromMs, toMs): the real zero-run detector sees them. */
    data class ZeroRun(val fromMs: Int, val toMs: Int) : Injection

    /**
     * The platform silences us (zeros + `isClientSilenced` true) in [fromMs, toMs): another app took
     * the mic, or ([otherApp] false) the system mic toggle.
     */
    data class ClientSilenced(val fromMs: Int, val toMs: Int, val otherApp: Boolean = true) : Injection

    /**
     * A phone or VoIP call owns the mic in [fromMs, toMs): the mode change is reported at both ends,
     * and the call's audio is silence (exact zeros, which don't count as a zero run).
     */
    data class Call(val fromMs: Int, val toMs: Int) : Injection

    /** The input moves to [to]; moving off an external mic starts a new epoch (`CaptureEngine.isRouteLoss`). */
    data class RouteChanged(val atMs: Int, val to: MicRoute, val reason: RouteReason = RouteReason.ROUTING_CALLBACK) : Injection

    /** `read()` fails with [code]; [lostMs] of audio are dropped; the recorder reopens as a new epoch. */
    data class ReadError(val atMs: Int, val code: Int = ERROR_DEAD_OBJECT, val lostMs: Int = 0) : Injection

    /** Force an `audio_anchor` (as on session open/close). */
    data class Anchor(val atMs: Int) : Injection

    companion object {
        /** `AudioRecord.ERROR_DEAD_OBJECT`. */
        const val ERROR_DEAD_OBJECT = -6
    }
}

/**
 * [AudioCapture] that plays fixture audio (16 kHz mono PCM16, e.g. from [Wav] or [TestAudio]) into a
 * real [PcmRing] through the same [CaptureEngine] as the device recorder (08 §9.2). Time comes from
 * a [VirtualClock], advanced by each block's duration as it is "read".
 *
 * - [realtimeFactor] = 0 (default): nothing moves until the test calls [step], [runFor] or [runToEnd].
 *   Deterministic; use this in unit tests.
 * - [realtimeFactor] = N > 0: [start] spawns a writer thread that plays at N× real time (wall sleep
 *   of block/N between reads) until the audio ends; [awaitEnd] waits for it.
 *
 * Synthetic anchors: `framePosition = readFrames − anchorLatencyFrames`, `nanoTime = now − latency`,
 * at the engine's cadence (5 s, epoch start, [requestAnchor], [Injection.Anchor]).
 */
class FixtureAudioCapture(
    private val clock: VirtualClock,
    private val audio: ShortArray,
    script: List<Injection> = emptyList(),
    private val realtimeFactor: Double = 0.0,
    ringCapacityFrames: Int = PcmRing.DEFAULT_CAPACITY_FRAMES,
    private val anchorLatencyFrames: Int = 0,
    private var route: MicRoute = MicRoute.BuiltIn,
) : AudioCapture {
    init { require(realtimeFactor >= 0.0 && anchorLatencyFrames >= 0) }

    override val ring = PcmRing(AudioEpoch(0, clock.mono(), clock.bootCount()), ringCapacityFrames)

    /** Every signal, in order (the [signals] flow drops when nobody collects). */
    val signalLog: MutableList<AudioSignal> = CopyOnWriteArrayList()
    private val engine = CaptureEngine(ring, clock, onSignal = { signalLog += it })

    override val epoch: StateFlow<AudioEpoch?> get() = engine.epoch
    override val signals: SharedFlow<AudioSignal> get() = engine.signals

    private val lock = Any()

    /** Each epoch's first fixture frame: epoch frames restart at 0, so a replay maps them back to fixture time. */
    val epochStarts: MutableMap<Int, Int> = java.util.concurrent.ConcurrentHashMap()
    private var cfg = CaptureConfig()
    private var buf = ShortArray(cfg.readFrames)
    private var running = false
    private var thread: Thread? = null

    /** Next fixture frame to play. */
    var mediaFrame: Int = 0
        private set

    private val zeroWindows = script.mapNotNull {
        when (it) {
            is Injection.ZeroRun -> frames(it.fromMs) until frames(it.toMs)
            is Injection.ClientSilenced -> frames(it.fromMs) until frames(it.toMs)
            is Injection.Call -> frames(it.fromMs) until frames(it.toMs)
            else -> null
        }
    }
    private val callWindows = script.filterIsInstance<Injection.Call>().map { frames(it.fromMs) until frames(it.toMs) }

    private sealed interface Action { val frame: Int }
    private data class Silence(override val frame: Int, val on: Boolean, val otherApp: Boolean = true) : Action
    private data class Route(override val frame: Int, val to: MicRoute, val reason: RouteReason) : Action
    private data class Fail(override val frame: Int, val code: Int, val lost: Int) : Action
    private data class ForceAnchor(override val frame: Int) : Action
    private data class CallMode(override val frame: Int, val on: Boolean) : Action

    private val actions: List<Action> = script.flatMap {
        when (it) {
            is Injection.ClientSilenced -> listOf(Silence(frames(it.fromMs), true, it.otherApp), Silence(frames(it.toMs), false))
            is Injection.RouteChanged -> listOf(Route(frames(it.atMs), it.to, it.reason))
            is Injection.ReadError -> listOf(Fail(frames(it.atMs), it.code, frames(it.lostMs)))
            is Injection.Anchor -> listOf(ForceAnchor(frames(it.atMs)))
            is Injection.Call -> listOf(CallMode(frames(it.fromMs), true), CallMode(frames(it.toMs), false))
            else -> emptyList()
        }
    }.sortedBy { it.frame }
    private var nextAction = 0

    override val isRunning: Boolean get() = synchronized(lock) { running }

    val isAtEnd: Boolean get() = synchronized(lock) { mediaFrame >= audio.size }

    /** The next fixture frame to play. */
    val position: Int get() = synchronized(lock) { mediaFrame }

    override fun currentRoute(): MicRoute = engine.route

    override fun requestAnchor() = engine.requestAnchor()

    override fun start(cfg: CaptureConfig, reason: EpochReason): AudioEpoch {
        val e = synchronized(lock) {
            check(!running) { "capture already running" }
            this.cfg = cfg
            buf = ShortArray(cfg.readFrames)
            running = true
            begin(reason)
        }
        if (realtimeFactor > 0.0) {
            val blockNs = cfg.readFrames * MonoNanos.PER_SECOND / PcmRing.SAMPLE_RATE
            val sleepNs = (blockNs / realtimeFactor).toLong()
            thread = Thread({
                while (step()) LockSupport.parkNanos(sleepNs)
            }, "fixture-audio-capture").also { it.isDaemon = true; it.start() }
        }
        return e
    }

    override fun restart(reason: EpochReason) = synchronized(lock) {
        check(running) { "not running" }
        engine.endEpoch()
        begin(reason)
        Unit
    }

    override fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
        }
        thread?.join(2_000)
        thread = null
        synchronized(lock) {
            engine.stopped()
            ring.wipe()
        }
    }

    /** Plays one read (≤ [CaptureConfig.readFrames]). Returns false when stopped or out of audio. */
    fun step(): Boolean = synchronized(lock) {
        if (!running || mediaFrame >= audio.size) return false
        while (nextAction < actions.size && actions[nextAction].frame <= mediaFrame) apply(actions[nextAction++])
        if (mediaFrame >= audio.size) return false
        val n = minOf(cfg.readFrames, audio.size - mediaFrame)
        audio.copyInto(buf, 0, mediaFrame, mediaFrame + n)
        for (w in zeroWindows) {
            val from = maxOf(w.first, mediaFrame)
            val to = minOf(w.last + 1, mediaFrame + n)
            if (from < to) buf.fill(0, from - mediaFrame, to - mediaFrame)
        }
        clock.advance(n * MonoNanos.PER_SECOND / PcmRing.SAMPLE_RATE)
        engine.onFrames(buf, 0, n, callActive = callWindows.any { mediaFrame in it })
        mediaFrame += n
        if (engine.anchorDue()) {
            val latencyNs = anchorLatencyFrames * MonoNanos.PER_SECOND / PcmRing.SAMPLE_RATE
            engine.onTimestamp(engine.readFrames - anchorLatencyFrames, (clock.mono() - latencyNs).value)
        }
        true
    }

    /** Plays [ms] of audio (or to the end). */
    fun runFor(ms: Int) {
        val target = mediaFrame + frames(ms)
        while (mediaFrame < target) if (!step()) break
    }

    fun runToEnd() {
        while (true) if (!step()) break
    }

    /** Threaded mode: waits until the audio has been played. */
    fun awaitEnd(timeoutMs: Long): Boolean {
        thread?.join(timeoutMs)
        return isAtEnd
    }

    private fun apply(a: Action) {
        when (a) {
            is Silence -> engine.onClientSilenced(a.on, a.otherApp)
            is Route -> {
                route = a.to
                // As AndroidAudioCapture: losing the external mic reopens the recorder in a new epoch.
                if (engine.onRoute(a.to, a.reason)) {
                    engine.endEpoch()
                    begin(EpochReason.ROUTE)
                }
            }
            is CallMode -> engine.onCallState(a.on)
            is Fail -> {
                engine.onReadError(a.code)
                engine.endEpoch()
                mediaFrame = minOf(audio.size, mediaFrame + a.lost)
                clock.advance(a.lost * MonoNanos.PER_SECOND / PcmRing.SAMPLE_RATE)
                begin(EpochReason.READ_ERROR)
            }
            is ForceAnchor -> engine.requestAnchor()
        }
    }

    private fun begin(reason: EpochReason): AudioEpoch =
        engine.beginEpoch(cfg, reason, cfg.source, route).also { epochStarts[it.index] = mediaFrame }

    override fun toString() = "FixtureAudioCapture(frames=${audio.size}, at=$mediaFrame, epoch=${epoch.value?.index})"

    private fun frames(ms: Int) = TestAudio.frames(ms)
}
