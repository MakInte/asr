package fieldvoice.core.model

import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.Trigger

/**
 * `SystemClock.elapsedRealtimeNanos()` (= `AudioTimestamp.TIMEBASE_BOOTTIME`): monotonic, counts
 * through deep sleep, resets on reboot. Only comparable within one boot. Wall-clock changes
 * never move it.
 */
@JvmInline value class MonoNanos(val value: Long) : Comparable<MonoNanos> {
    /** Elapsed nanoseconds from [o] to this. */
    operator fun minus(o: MonoNanos): Long = value - o.value
    operator fun plus(ns: Long) = MonoNanos(value + ns)
    operator fun minus(ns: Long) = MonoNanos(value - ns)
    override fun compareTo(other: MonoNanos) = value.compareTo(other.value)
    override fun toString() = "${value}ns"

    companion object {
        const val PER_MS = 1_000_000L
        const val PER_SECOND = 1_000_000_000L
    }
}

/** Frames read from the AudioRecord within one [AudioEpoch]. 16 kHz mono => 1 frame = 62.5 µs. */
@JvmInline value class FramePos(val value: Long) : Comparable<FramePos> {
    operator fun minus(o: FramePos): Long = value - o.value
    operator fun plus(frames: Long) = FramePos(value + frames)
    operator fun minus(frames: Long) = FramePos(value - frames)
    override fun compareTo(other: FramePos) = value.compareTo(other.value)
    override fun toString() = "frame $value"
}

/** One unbroken run of microphone capture with its own anchors (GLOSSARY "Audio epoch"). */
data class AudioEpoch(val index: Int, val startedAt: MonoNanos, val bootCount: Int)

interface MonoClock {
    /** `elapsedRealtimeNanos`. */
    fun mono(): MonoNanos
    /** `System.currentTimeMillis`; may jump (user, NITZ, NTP). Never use it to order or time things. */
    fun wallMillis(): Long
    /** `Settings.Global.BOOT_COUNT`. */
    fun bootCount(): Int
}

/**
 * How a Session was triggered. This *is* the wire enum `session_start.trigger` from
 * /schemas, so the app and the wire cannot drift apart.
 */
typealias TriggerSource = Trigger

/**
 * Frame ↔ mono conversion for one epoch, pinned at one `audio_anchor`
 * (`frame_pos` was captured at `t_mono_ns`, 08 §4.6).
 *
 * Rule: `mono(f) = anchorMono + (f − anchorFrame) · 1e9 / sampleRate`, and `frameAt` is its
 * floor inverse, so `frameAt(monoAt(f)) == f` exactly. At 16 kHz one frame is exactly
 * 62 500 ns, so both directions are exact integers. The nominal rate is used; the server may
 * refine with a per-epoch least-squares fit over all anchors to absorb sample-rate drift.
 * Valid for |Δframes| up to ~9.2e9 (≈ 6 days at 16 kHz) before overflow.
 */
data class FrameTimeline(
    val anchorFrame: FramePos,
    val anchorMono: MonoNanos,
    val sampleRate: Int = SAMPLE_RATE_HZ,
) {
    init { require(sampleRate > 0) }

    fun monoAt(frame: FramePos): MonoNanos = anchorMono + nanosFor(frame - anchorFrame)

    /** The last frame starting at or before [mono]: the largest f with `monoAt(f) <= mono`. */
    fun frameAt(mono: MonoNanos): FramePos {
        val dNs = mono - anchorMono
        // floor(f·1e9/r) <= d  <=>  f <= floor(((d+1)·r − 1) / 1e9)
        return anchorFrame + Math.floorDiv((dNs + 1) * sampleRate - 1, MonoNanos.PER_SECOND)
    }

    /** Frame count → duration in ns (floor; exact at 16 kHz). */
    fun nanosFor(frames: Long): Long = Math.floorDiv(frames * MonoNanos.PER_SECOND, sampleRate.toLong())

    companion object {
        const val SAMPLE_RATE_HZ = 16_000

        /** From an `audio_anchor` event: its `frame_pos` was sampled at its `t_mono_ns`. */
        fun of(event: SessionEvent, sampleRate: Int = SAMPLE_RATE_HZ): FrameTimeline {
            val body = event.body as? EventBody.AudioAnchor ?: error("not an audio_anchor: ${event.type}")
            return FrameTimeline(FramePos(body.framePos), MonoNanos(event.tMonoNs), sampleRate)
        }
    }
}
