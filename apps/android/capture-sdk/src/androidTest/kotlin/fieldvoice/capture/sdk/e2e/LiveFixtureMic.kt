package fieldvoice.capture.sdk.e2e

import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.AudioSignal
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.CaptureEngine
import fieldvoice.core.audio.MicRoute
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EpochReason
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Random
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.LockSupport

/**
 * The microphone of the scripted run (T4.7): the real service's capture path with fixture speech in
 * place of `AudioRecord`, played in **real time** on the runtime clock, so everything downstream (ring,
 * spotter, VAD, chunks, uploads, the review's 2 s quiet rule) runs as it does with a person talking.
 *
 * Between utterances it plays a Gaussian floor ([floorSigma], as the replay cases' `noise.floor`), never
 * exact zeros (that would be a blocked mic, F3). [say] queues a clip; the writer plays queued clips in
 * order, each followed by nothing but the floor.
 *
 * The phone's own read-back is *not* mixed in: the worker in this run waits for the phone to finish
 * speaking. Barge-in over the read-back is the replay suite's (`tts_*` cases).
 */
internal class LiveFixtureMic(
    private val clock: MonoClock,
    onSignal: (AudioSignal) -> Unit,
    private val floorSigma: Double = 30.0,
    seed: Long = 7,
) : AudioCapture {
    override val ring = PcmRing(AudioEpoch(0, clock.mono(), clock.bootCount()))
    private val engine = CaptureEngine(ring, clock, onSignal = onSignal)
    override val epoch: StateFlow<AudioEpoch?> get() = engine.epoch
    override val signals: SharedFlow<AudioSignal> get() = engine.signals

    private val rnd = Random(seed)
    private val queue = ConcurrentLinkedQueue<ShortArray>()
    private var playing: ShortArray? = null
    private var at = 0
    @Volatile private var speaking = false
    @Volatile private var running = false
    private var thread: Thread? = null
    private var cfg = CaptureConfig()

    override val isRunning: Boolean get() = running

    /** Queues [pcm] (16 kHz mono) to be said after whatever is queued. */
    fun say(pcm: ShortArray) {
        queue += pcm
        speaking = true
    }

    /** Blocks until everything queued has been played (or [timeoutMs]). */
    fun awaitQuiet(timeoutMs: Long = 30_000): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (speaking && System.nanoTime() < end) Thread.sleep(20)
        return !speaking
    }

    override fun start(cfg: CaptureConfig, reason: EpochReason): AudioEpoch {
        check(!running) { "already running" }
        this.cfg = cfg
        running = true
        val e = engine.beginEpoch(cfg, reason, cfg.source, MicRoute.BuiltIn)
        thread = Thread(::pump, "live-fixture-mic").also { it.isDaemon = true; it.start() }
        return e
    }

    override fun restart(reason: EpochReason) {
        engine.endEpoch()
        engine.beginEpoch(cfg, reason, cfg.source, MicRoute.BuiltIn)
    }

    override fun requestAnchor() = engine.requestAnchor()

    override fun stop() {
        if (!running) return
        running = false
        thread?.join(2_000)
        thread = null
        engine.stopped()
        ring.wipe()
    }

    override fun currentRoute(): MicRoute = engine.route

    /** One read every [CaptureConfig.readFrames] of wall time, on absolute deadlines (no drift). */
    private fun pump() {
        val n = cfg.readFrames
        val buf = ShortArray(n)
        val blockNs = n * MonoNanos.PER_SECOND / PcmRing.SAMPLE_RATE
        var deadline = System.nanoTime()
        while (running) {
            fill(buf)
            engine.onFrames(buf, 0, n)
            // As AudioRecord's timestamp: the frame just read was captured now.
            if (engine.anchorDue()) engine.onTimestamp(engine.readFrames, clock.mono().value)
            deadline += blockNs
            val wait = deadline - System.nanoTime()
            if (wait > 0) LockSupport.parkNanos(wait)
        }
    }

    private fun fill(buf: ShortArray) {
        for (i in buf.indices) {
            var s = rnd.nextGaussian() * floorSigma
            val clip = playing ?: queue.poll()?.also { playing = it; at = 0 }
            if (clip != null) {
                s += clip[at++]
                if (at >= clip.size) {
                    playing = null
                    if (queue.isEmpty()) speaking = false
                }
            }
            buf[i] = s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
