package fieldvoice.core.audio

import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.GapCause
import fieldvoice.core.model.session.MicCause
import fieldvoice.core.model.session.RouteReason

/**
 * What the capture layer reports besides PCM (08 §1.3). Frames are positions within [epoch]'s ring.
 * [at] is the mono time the event happened; for [Anchor] it is `AudioTimestamp.nanoTime`.
 */
sealed interface AudioSignal {
    val at: MonoNanos
    val epoch: Int

    data class EpochStarted(
        override val at: MonoNanos,
        val audioEpoch: AudioEpoch,
        val reason: EpochReason,
        val source: AudioSourceKind,
        val route: MicRoute,
        val sampleRate: Int = PcmRing.SAMPLE_RATE,
    ) : AudioSignal { override val epoch get() = audioEpoch.index }

    /** `getTimestamp(TIMEBASE_BOOTTIME)`: frame [framePos] was captured at [at]; [readFrames] = our count. */
    data class Anchor(override val at: MonoNanos, override val epoch: Int, val framePos: Long, val readFrames: Long) : AudioSignal

    /**
     * Concurrent-capture silencing changed (F3). When it ends, [sinceFrame] is where it began.
     * [byEpochEnd]: closed because the recorder went away, not because the platform said so.
     * [otherApp]: another app was recording when it began (camera, assistant, E16). False: nobody
     * else was, so the system silenced us: the mic toggle on Android 12+ (E2) does it this way.
     */
    data class ClientSilenced(
        override val at: MonoNanos, override val epoch: Int, val silenced: Boolean,
        val frame: Long, val sinceFrame: Long = frame, val byEpochEnd: Boolean = false,
        val otherApp: Boolean = true,
    ) : AudioSignal

    /**
     * ≥ zeroRunMs of exact digital zeros began at [startFrame] ([ended] = false, reported once the
     * threshold is reached), or ended at [endFrame] (exclusive).
     */
    data class ZeroRun(
        override val at: MonoNanos, override val epoch: Int, val startFrame: Long, val ended: Boolean,
        val endFrame: Long? = null, val byEpochEnd: Boolean = false,
    ) : AudioSignal {
        val frames: Long get() = (endFrame ?: startFrame) - startFrame
    }

    /**
     * The routed input changed. [newEpoch]: the input we were on went away (an earbud or headset
     * dropped, 08 §2.5 E3), so the recorder restarts and this epoch ends shortly after [frame].
     */
    data class RouteChanged(
        override val at: MonoNanos, override val epoch: Int, val from: MicRoute, val to: MicRoute,
        val reason: RouteReason, val latencyMs: Int? = null, val newEpoch: Boolean = false, val frame: Long = 0,
    ) : AudioSignal

    /**
     * A phone or VoIP call started or ended (audio mode IN_CALL / IN_COMMUNICATION / CALL_SCREENING,
     * 08 §2.5 E1). The call owns the mic, so our audio is silence meanwhile. [epoch] is -1 when the
     * recorder is stopped.
     */
    data class CallState(override val at: MonoNanos, override val epoch: Int, val inCall: Boolean, val frame: Long) : AudioSignal

    /** `AudioRecord.read` returned [code] < 0 at [frame]. The epoch ends here. */
    data class ReadError(override val at: MonoNanos, override val epoch: Int, val frame: Long, val code: Int) : AudioSignal

    /** A ring consumer lost [lostFrames] from [fromFrame] (`PcmRing.OVERRUN`). Emitted by consumers. */
    data class Overrun(
        override val at: MonoNanos, override val epoch: Int, val consumer: String, val fromFrame: Long, val lostFrames: Long,
    ) : AudioSignal

    /** The recorder could not be (re)opened; capture has stopped. */
    data class CaptureFailed(override val at: MonoNanos, override val epoch: Int, val code: Int, val detail: String) : AudioSignal
}

/**
 * [AudioSignal] → `events.jsonl` bodies (schemas/session-event.schema.json). The event's
 * `t_mono_ns` is [AudioSignal.at]; `seq`/`boot` are the event log's job.
 *
 * Gap rule: a mic outage writes an open `gap` (no `end_frame`) when it starts and a closed one with
 * the same `start_frame` and an `end_frame` when it ends; a reader pairs them by (epoch, start_frame,
 * cause). A `gap` that is never closed runs to the end of its epoch (read errors always do).
 */
object AudioEvents {
    const val TIMEBASE = "boottime"

    fun bodies(signal: AudioSignal): List<EventBody> = when (signal) {
        is AudioSignal.EpochStarted -> listOf(
            EventBody.AudioEpochStart(
                epoch = signal.epoch, sampleRate = signal.sampleRate, source = signal.source.wire,
                deviceType = signal.route.deviceType, reason = signal.reason, deviceName = signal.route.eventName,
            ),
        )
        is AudioSignal.Anchor -> listOf(EventBody.AudioAnchor(signal.epoch, signal.framePos, signal.readFrames, TIMEBASE))
        is AudioSignal.ClientSilenced -> listOf(
            EventBody.MicState(signal.silenced, MicCause.CLIENT_SILENCED),
            if (signal.silenced) EventBody.Gap(signal.epoch, signal.frame, GapCause.SILENCED)
            else EventBody.Gap(signal.epoch, signal.sinceFrame, GapCause.SILENCED, endFrame = signal.frame),
        )
        is AudioSignal.ZeroRun -> listOf(
            EventBody.MicState(!signal.ended, MicCause.ZERO_RUN),
            EventBody.Gap(signal.epoch, signal.startFrame, GapCause.ZERO, endFrame = if (signal.ended) signal.endFrame else null),
        )
        is AudioSignal.RouteChanged -> listOfNotNull(
            EventBody.RouteChange(signal.from.wire, signal.to.wire, signal.reason, signal.latencyMs),
            if (signal.newEpoch) EventBody.Gap(signal.epoch, signal.frame, GapCause.ROUTE) else null,
        )
        is AudioSignal.CallState -> listOf(EventBody.MicState(signal.inCall, MicCause.CALL))
        is AudioSignal.ReadError -> listOf(EventBody.Gap(signal.epoch, signal.frame, GapCause.READ_ERROR))
        is AudioSignal.Overrun -> listOf(
            EventBody.Gap(signal.epoch, signal.fromFrame, GapCause.OVERRUN, endFrame = signal.fromFrame + signal.lostFrames),
        )
        is AudioSignal.CaptureFailed -> listOf(EventBody.Error("audio_start_failed", "code=${signal.code} ${signal.detail}".take(500)))
    }
}
