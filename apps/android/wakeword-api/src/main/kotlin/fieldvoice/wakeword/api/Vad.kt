package fieldvoice.wakeword.api

import fieldvoice.core.model.FramePos
import kotlinx.serialization.Serializable

/** A change of the speech/no-speech decision, at the frame where it happened (08 §1.4). */
sealed interface VadTransition {
    val frame: FramePos

    /** Speech began at [frame] (the first window of the run, reported after [VadConfig.minSpeechMs]). */
    data class SpeechStart(override val frame: FramePos) : VadTransition

    /** Speech ended at [frame] (the end of the last speech window, reported after [VadConfig.minSilenceMs]). */
    data class SpeechEnd(override val frame: FramePos) : VadTransition
}

/**
 * Voice activity detector over 16 kHz mono PCM16 (08 §1.4, §4.3). Same feeding contract as
 * [WakeWordEngine.accept]: any block size, contiguous frames of one epoch, one thread. Transitions
 * are reported late (by the min speech/silence durations) but carry the frame where they happened.
 */
interface VoiceActivityDetector : AutoCloseable {
    /** "silero-vad". */
    val id: String
    /** Exact model id, e.g. "silero_vad.onnx/v4". */
    val modelId: String
    /** Analysis window in frames (Silero: 512 at 16 kHz). Callers may feed any block size. */
    val windowFrames: Int

    /** Feeds `pcm[off, off + frames)`, starting at [firstFrame]; a non-contiguous [firstFrame] resets first. */
    fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<VadTransition>

    /** True between a SpeechStart and the next SpeechEnd. */
    fun isSpeech(): Boolean

    /** Drops model and decision state; the next audio may start anywhere. Ends speech silently. */
    fun reset()
}

/**
 * VAD decision parameters (Silero's rule, 08 §4.3). Defaults are sherpa-onnx's, except
 * [minSilenceMs] = 300 (08 §4.3). They are config, not field-tuned: M1 has no field data yet.
 */
@Serializable
data class VadConfig(
    /** Speech starts when the window probability is above this. */
    val threshold: Float = 0.5f,
    /** Speech continues while the probability is above this; null = `threshold − 0.15` (Silero). */
    val negThreshold: Float? = null,
    /** A run of speech windows shorter than this is ignored. */
    val minSpeechMs: Int = 250,
    /** Speech ends after this much audio below [negThreshold]. */
    val minSilenceMs: Int = 300,
) {
    init {
        require(threshold in 0f..1f) { "vad threshold $threshold not in 0..1" }
        require(negThreshold == null || negThreshold in 0f..threshold) { "vad negThreshold $negThreshold not in 0..threshold" }
        require(minSpeechMs >= 0 && minSilenceMs >= 0) { "vad durations must be ≥ 0" }
    }

    val effectiveNegThreshold: Float get() = negThreshold ?: maxOf(threshold - 0.15f, 0.01f)
}

/**
 * Silero's speech decision with exact frame positions, as a pure state machine fed one window
 * probability at a time. `sherpa-onnx`'s `Vad.isSpeechDetected()` applies the same rule but hides
 * where speech started; this keeps the frames so KWS backfill and `vad` events are exact.
 */
class VadDecision(private val config: VadConfig, private val windowFrames: Int) {
    private val minSpeech = config.minSpeechMs.toLong() * KWS_SAMPLE_RATE / 1000
    private val minSilence = config.minSilenceMs.toLong() * KWS_SAMPLE_RATE / 1000

    /** In speech (a SpeechStart was emitted). */
    var speaking = false; private set
    private var runStart: Long? = null       // first frame of the current above-threshold run
    private var silenceStart: Long? = null   // first frame of the current below-negThreshold run while speaking

    /** The window `[start, start + windowFrames)` had speech probability [p]. */
    fun window(start: Long, p: Float): VadTransition? {
        val end = start + windowFrames
        if (!speaking) {
            if (p > config.threshold) {
                val s = runStart ?: start.also { runStart = it }
                if (end - s >= minSpeech) {
                    speaking = true; runStart = null; silenceStart = null
                    return VadTransition.SpeechStart(FramePos(s))
                }
            } else runStart = null
            return null
        }
        if (p > config.effectiveNegThreshold) { silenceStart = null; return null }
        val s = silenceStart ?: start.also { silenceStart = it }
        if (end - s >= minSilence) {
            speaking = false; silenceStart = null
            return VadTransition.SpeechEnd(FramePos(s))
        }
        return null
    }

    fun reset() { speaking = false; runStart = null; silenceStart = null }
}
