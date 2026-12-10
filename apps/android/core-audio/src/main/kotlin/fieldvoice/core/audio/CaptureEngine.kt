package fieldvoice.core.audio

import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.RouteReason
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The platform-free half of an [AudioCapture]: epochs, writing into the [ring], the zero-run
 * detector, anchor cadence, silencing and route bookkeeping, and the [signals] they produce. The
 * Android recorder and the JVM fixture both drive one of these, so everything here is JVM-tested.
 *
 * Threads: [beginEpoch], [endEpoch], [onFrames], [anchorDue], [onTimestamp] and [onReadError] belong
 * to the capture (writer) thread. [onClientSilenced], [onRoute] and [requestAnchor] may be called
 * from callback threads.
 */
class CaptureEngine(
    val ring: PcmRing,
    private val clock: MonoClock,
    firstEpochIndex: Int = 0,
    private val onSignal: ((AudioSignal) -> Unit)? = null,
) {
    private val _signals = MutableSharedFlow<AudioSignal>(
        extraBufferCapacity = SIGNAL_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val signals: SharedFlow<AudioSignal> = _signals.asSharedFlow()

    private val _epoch = MutableStateFlow<AudioEpoch?>(null)
    val epoch: StateFlow<AudioEpoch?> = _epoch.asStateFlow()

    private var nextIndex = firstEpochIndex
    private var cfg = CaptureConfig()
    @Volatile private var epochIndex = -1

    // ---- anchors -------------------------------------------------------------------------------
    @Volatile private var anchorForced = false
    private var lastAnchorAt: MonoNanos? = null

    // ---- zero run --------------------------------------------------------------------------------
    private var closingEpoch = false
    private var zero = ZeroRunDetector(ZeroRunDetector.framesFor(cfg.zeroRunMs), ZeroListener())

    // ---- silencing (callback threads) ------------------------------------------------------------
    private val silenceLock = Any()
    @Volatile private var silencedSince = -1L
    val isClientSilenced: Boolean get() = silencedSince >= 0

    // ---- route -----------------------------------------------------------------------------------
    @Volatile var route: MicRoute = MicRoute.Unknown(0)
        private set

    /** Frames read in the current epoch == the ring's write position. */
    val readFrames: Long get() = ring.writePos().value

    /** Starts the next epoch: resets the ring to frame 0, forces an anchor, emits [AudioSignal.EpochStarted]. */
    fun beginEpoch(config: CaptureConfig, reason: EpochReason, source: AudioSourceKind, route: MicRoute): AudioEpoch {
        cfg = config
        val e = AudioEpoch(nextIndex++, clock.mono(), clock.bootCount())
        ring.startEpoch(e)
        zero = ZeroRunDetector(ZeroRunDetector.framesFor(config.zeroRunMs, config.sampleRate), ZeroListener())
        silencedSince = -1L
        lastAnchorAt = null
        anchorForced = true
        this.route = route
        epochIndex = e.index
        _epoch.value = e
        emit(AudioSignal.EpochStarted(e.startedAt, e, reason, source, route, config.sampleRate))
        return e
    }

    /** Closes open outages at the last frame. Call before the recorder is released. */
    fun endEpoch() {
        if (epochIndex < 0) return
        val end = readFrames
        closingEpoch = true
        zero.end(end)
        closingEpoch = false
        synchronized(silenceLock) {
            val since = silencedSince
            if (since >= 0) {
                silencedSince = -1L
                emit(AudioSignal.ClientSilenced(clock.mono(), epochIndex, false, end, since, byEpochEnd = true))
            }
        }
    }

    /** Stopped: no epoch. */
    fun stopped() {
        endEpoch()
        epochIndex = -1
        _epoch.value = null
    }

    /** Writes [n] frames to the ring and runs the zero-run detector. Capture thread only. */
    fun onFrames(buf: ShortArray, off: Int, n: Int, callActive: Boolean = false) {
        if (n <= 0) return
        val start = ring.writePos().value
        ring.write(buf, off, n)
        zero.process(buf, off, n, start, suppressed = callActive || isClientSilenced)
    }

    fun requestAnchor() { anchorForced = true }

    /** True if an anchor should be taken now (epoch start, forced, or [CaptureConfig.anchorPeriodMs] since the last). */
    fun anchorDue(now: MonoNanos = clock.mono()): Boolean {
        if (anchorForced) return true
        val last = lastAnchorAt ?: return true
        return now - last >= cfg.anchorPeriodMs * MonoNanos.PER_MS
    }

    /** Records an `AudioTimestamp` (TIMEBASE_BOOTTIME). Cadence is on our clock, not the timestamp's. */
    fun onTimestamp(framePosition: Long, nanoTime: Long) {
        anchorForced = false
        lastAnchorAt = clock.mono()
        emit(AudioSignal.Anchor(MonoNanos(nanoTime), epochIndex, maxOf(0L, framePosition), readFrames))
    }

    fun onReadError(code: Int) {
        emit(AudioSignal.ReadError(clock.mono(), epochIndex, readFrames, code))
    }

    fun onCaptureFailed(code: Int, detail: String) {
        emit(AudioSignal.CaptureFailed(clock.mono(), epochIndex, code, detail))
    }

    /** Platform silencing state for our client; only changes are reported. */
    fun onClientSilenced(silenced: Boolean) {
        if (epochIndex < 0) return
        synchronized(silenceLock) {
            val since = silencedSince
            val frame = readFrames
            if (silenced && since < 0) {
                silencedSince = frame
                emit(AudioSignal.ClientSilenced(clock.mono(), epochIndex, true, frame))
            } else if (!silenced && since >= 0) {
                silencedSince = -1L
                emit(AudioSignal.ClientSilenced(clock.mono(), epochIndex, false, frame, since))
            }
        }
    }

    /** The routed input is now [to]; reported only if it differs. */
    fun onRoute(to: MicRoute, reason: RouteReason, latencyMs: Int? = null) {
        val from = route
        if (from == to) return
        route = to
        if (epochIndex >= 0) emit(AudioSignal.RouteChanged(clock.mono(), epochIndex, from, to, reason, latencyMs))
    }

    fun emit(signal: AudioSignal) {
        _signals.tryEmit(signal)
        onSignal?.invoke(signal)
    }

    private inner class ZeroListener : ZeroRunDetector.Listener {
        override fun onZeroRunStarted(startFrame: Long, atFrame: Long) =
            emit(AudioSignal.ZeroRun(clock.mono(), epochIndex, startFrame, ended = false))

        override fun onZeroRunEnded(startFrame: Long, endFrame: Long) =
            emit(AudioSignal.ZeroRun(clock.mono(), epochIndex, startFrame, ended = true, endFrame = endFrame, byEpochEnd = closingEpoch))
    }

    companion object {
        const val SIGNAL_BUFFER = 1024
    }
}
