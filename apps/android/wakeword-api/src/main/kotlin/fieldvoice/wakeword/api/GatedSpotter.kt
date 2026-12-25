package fieldvoice.wakeword.api

import fieldvoice.core.model.FramePos
import kotlinx.serialization.Serializable

/** What the listener reports, in frame order: VAD transitions and keyword hits. */
sealed interface ListenEvent {
    val frame: FramePos

    data class Vad(val transition: VadTransition) : ListenEvent { override val frame get() = transition.frame }

    data class Keyword(val detection: Detection) : ListenEvent { override val frame get() = detection.endFrame }
}

/** VAD gating of the keyword spotter (08 §4.3 "VAD-gated KWS"). */
@Serializable
data class GateConfig(
    /** Off: the spotter hears every frame (T1.9 behaviour). */
    val enabled: Boolean = true,
    /**
     * Keep feeding the spotter this long after speech ends. Below 1 500 ms on purpose: sherpa-onnx
     * KWS resets its decoder by itself after ~1.5 s of trailing silence, and a phrase whose onset
     * lands on that reset is lost (evals/wakeword/report.json, T3.1). With the gate the spotter
     * never sees that much silence; each utterance starts a fresh stream instead.
     */
    val hangoverMs: Int = 1_000,
    /** On SpeechStart the spotter is reset and re-fed from this long before the speech start. */
    val backfillMs: Int = 300,
    /**
     * A keyword's start is moved up to the VAD's speech start minus this (T3.2). Silero fires late on
     * soft and unvoiced onsets ("okay", "continue": up to +290 ms on the T3.1 host replay), so the
     * guard centres the wake phrase's start error: −143…+72 ms on that replay, inside 13's ±150 ms,
     * and the 250 ms wake pre-roll covers the late tail. Field voices may need another value (M1).
     */
    val startGuardMs: Int = 120,
) {
    init { require(hangoverMs >= 0 && backfillMs >= 0 && startGuardMs >= 0) { "gate durations must be ≥ 0" } }
}

/**
 * The KWS thread's per-block work (08 §4.1 T2): the VAD runs on every frame; the keyword spotter
 * runs only around speech. When the VAD reports a SpeechStart the spotter is reset to
 * `speechStart − backfill` and re-fed from a short history of this listener's own audio (the
 * capture ring would do the same), so the phrase onset is never cut. After `hangover` without
 * speech the spotter stops being fed.
 *
 * **Phrase start (T3.2).** Engines estimate a keyword's start early on purpose (sherpa: end − token
 * span − 1 s). The VAD knows where the utterance began to a window (32 ms), so a keyword's
 * `startFrame` is moved up to the latest SpeechStart before its end, less [GateConfig.startGuardMs], when that lies inside the engine's
 * window. A phrase said mid-utterance keeps the engine's estimate (the speech began earlier still), so
 * the estimate only ever moves later within [engine start, end) and never past where speech began.
 *
 * Pure JVM and engine-neutral; one thread. Audio never leaves this class except into the two
 * engines (the history is overwritten in place).
 */
class GatedSpotter(
    val engine: WakeWordEngine,
    val vad: VoiceActivityDetector,
    private val config: GateConfig = GateConfig(),
) : AutoCloseable {
    private val backfill = config.backfillMs.toLong() * KWS_SAMPLE_RATE / 1000
    private val hangover = config.hangoverMs.toLong() * KWS_SAMPLE_RATE / 1000
    private val startGuard = config.startGuardMs.toLong() * KWS_SAMPLE_RATE / 1000

    // History ring: enough for the VAD's reporting delay (min speech + a window) plus the backfill.
    private val history = ShortArray(HISTORY_FRAMES)
    private var historyEnd = 0L      // absolute frame after the newest stored sample
    private var historyStart = 0L    // oldest absolute frame still valid in [history]

    private var next: FramePos? = null
    private var open = false         // the spotter is being fed
    private var fedUpTo = 0L         // spotter has heard frames < fedUpTo
    private var lastSpeechEnd: Long? = null
    /** Recent SpeechStart frames, newest last (a block can hold a start after a keyword's end). */
    private val speechStarts = ArrayDeque<Long>(SPEECH_STARTS_KEPT)

    /** Frames the spotter decoded since creation (gating's saving; T1.10's sampler can read it). */
    var spotterFrames = 0L; private set

    /** True while the spotter is being fed. */
    val isOpen: Boolean get() = open || !config.enabled

    /**
     * Activates [setName] on the engine; the gate state stays (a set switch mid-speech keeps listening).
     *
     * [rehear] (Rscribe T8.5): while the gate is open, the new set hears again from there, out of the kept history,
     * on the next [accept]. A wake phrase is reported a moment after it ends, and the audio read since went to the
     * old set; "okay Rscribe, mark fixed" in one breath would otherwise lose the start of "mark fixed".
     */
    fun activate(setName: String, at: FramePos, epoch: Int, rehear: FramePos? = null) {
        if (next != at) restartGate(at)
        val from = rehear?.takeIf { open && config.enabled && it < at && it.value >= historyStart } ?: at
        engine.activate(setName, from, epoch)
        fedUpTo = from.value
    }

    fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<ListenEvent> {
        require(off >= 0 && frames >= 0 && off + frames <= pcm.size) { "bad range off=$off frames=$frames size=${pcm.size}" }
        if (frames == 0) return emptyList()
        if (firstFrame != next) restart(firstFrame)
        remember(pcm, off, frames, firstFrame.value)
        next = firstFrame + frames.toLong()
        val end = next!!.value

        val out = ArrayList<ListenEvent>(0)
        val transitions = vad.accept(pcm, off, frames, firstFrame)
        if (!config.enabled) {
            transitions.forEach { if (it is VadTransition.SpeechStart) rememberSpeechStart(it.frame.value) }
            transitions.mapTo(out) { ListenEvent.Vad(it) }
            feed(pcm, off, frames, firstFrame.value, out)
            out.sortBy { it.frame.value }
            return out
        }
        for (t in transitions) {
            out += ListenEvent.Vad(t)
            when (t) {
                is VadTransition.SpeechStart -> {
                    rememberSpeechStart(t.frame.value)
                    lastSpeechEnd = null
                    if (!open) {
                        open = true
                        val from = maxOf(t.frame.value - backfill, historyStart)
                        engine.reset(FramePos(from))
                        fedUpTo = from
                    }
                }
                is VadTransition.SpeechEnd -> lastSpeechEnd = t.frame.value
            }
        }
        if (open) {
            // Catch up from history (backfill), then this block.
            if (fedUpTo < firstFrame.value) replay(fedUpTo, firstFrame.value, out)
            val skip = (maxOf(fedUpTo, firstFrame.value) - firstFrame.value).toInt()
            if (skip < frames) feed(pcm, off + skip, frames - skip, firstFrame.value + skip, out)
            val quietSince = lastSpeechEnd
            if (!vad.isSpeech() && quietSince != null && end - quietSince >= hangover) {
                open = false
                lastSpeechEnd = null
            }
        }
        out.sortBy { it.frame.value }
        return out
    }

    /** Forgets the gate and both engines' state; the next audio starts at [at]. */
    fun reset(at: FramePos) = restart(at)

    override fun close() {
        engine.close()
        vad.close()
    }

    private fun restart(at: FramePos) {
        restartGate(at)
        engine.reset(at)
    }

    private fun rememberSpeechStart(frame: Long) {
        if (speechStarts.size == SPEECH_STARTS_KEPT) speechStarts.removeFirst()
        speechStarts.addLast(frame)
    }

    /** The latest SpeechStart before the end, less the guard, if inside `(engine start, end)`; otherwise the engine's. */
    private fun refineStart(d: Detection): Detection {
        val s = (speechStarts.lastOrNull { it < d.endFrame.value } ?: return d) - startGuard
        return if (s > d.startFrame.value) d.copy(startFrame = FramePos(s)) else d
    }

    private fun restartGate(at: FramePos) {
        speechStarts.clear()
        vad.reset()
        open = false
        lastSpeechEnd = null
        historyStart = at.value
        historyEnd = at.value
        fedUpTo = at.value
        next = at
    }

    private fun feed(pcm: ShortArray, off: Int, frames: Int, first: Long, out: MutableList<ListenEvent>) {
        engine.accept(pcm, off, frames, FramePos(first)).mapTo(out) { ListenEvent.Keyword(refineStart(it)) }
        spotterFrames += frames
        fedUpTo = first + frames
    }

    /** Feeds [from, to) out of the history ring, in at most two contiguous pieces. */
    private fun replay(from: Long, to: Long, out: MutableList<ListenEvent>) {
        var f = maxOf(from, historyStart)
        if (f != fedUpTo) { engine.reset(FramePos(f)); fedUpTo = f }
        while (f < to) {
            val idx = (f % HISTORY_FRAMES).toInt()
            val n = minOf(to - f, (HISTORY_FRAMES - idx).toLong()).toInt()
            feed(history, idx, n, f, out)
            f += n
        }
    }

    private fun remember(pcm: ShortArray, off: Int, frames: Int, first: Long) {
        var i = 0
        while (i < frames) {
            val idx = ((first + i) % HISTORY_FRAMES).toInt()
            val n = minOf(frames - i, HISTORY_FRAMES - idx)
            pcm.copyInto(history, idx, off + i, off + i + n)
            i += n
        }
        historyEnd = first + frames
        historyStart = maxOf(historyStart, historyEnd - HISTORY_FRAMES)
    }

    companion object {
        /** 2 s: covers min speech (≤ 1 s in any sane config), the VAD window and the backfill. */
        const val HISTORY_FRAMES = 2 * KWS_SAMPLE_RATE

        private const val SPEECH_STARTS_KEPT = 4
    }
}
