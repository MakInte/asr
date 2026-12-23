package fieldvoice.wakeword.api

import fieldvoice.core.model.FramePos

/**
 * One keyword hit (08 §1.4). Frames are positions in the audio epoch [epoch] at 16 kHz.
 *
 * Holds no audio: only ids, a score and frame positions. That is what lets [DetectionLogger]
 * write it in measurement builds (T1.9).
 */
data class Detection(
    val keyword: Keyword,
    /** Engine confidence, if the engine exposes one. sherpa-onnx KWS does not (null). */
    val score: Float?,
    val engineId: String,
    val modelId: String,
    val epoch: Int,
    /** Estimated phrase start. Engines err early here: the server trims with the `wake` event. */
    val startFrame: FramePos,
    /** End of the audio the engine had decoded when it fired (phrase end + decode latency). */
    val endFrame: FramePos,
) {
    init { require(endFrame >= startFrame) { "endFrame $endFrame < startFrame $startFrame" } }
}

/**
 * Keyword spotter over 16 kHz mono PCM16 (08 §1.4). Engine-neutral: sherpa-onnx today, a
 * Porcupine adapter can implement the same contract later.
 *
 * The contract is synchronous ([accept] returns detections) so replay is deterministic and the
 * caller can backfill from the ring. Not thread-safe: call from one thread.
 */
interface WakeWordEngine : AutoCloseable {
    /** "sherpa-kws", "porcupine". Written as `engine` in `wake` events. */
    val id: String
    /** Exact model id, e.g. "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01". */
    val modelId: String
    /** Best block size to feed (sherpa: any; Porcupine: 512). Callers may feed any size. */
    val preferredChunkFrames: Int

    /** Builds one stream/handle per set, once (e.g. at shift start). Replaces earlier sets. */
    fun prepare(sets: List<KeywordSet>)

    /** Makes [setName] the active set and resets the stream origin to [at] in [epoch]. */
    fun activate(setName: String, at: FramePos, epoch: Int)

    /** Name of the active set, or null before [activate]. */
    val activeSet: String?

    /**
     * Feeds `pcm[off, off + frames)`, which starts at [firstFrame] of the active epoch. A
     * [firstFrame] that is not contiguous with the previous call resets the stream there.
     */
    fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection>

    /** Drops decoder state; the next audio is expected at [at]. */
    fun reset(at: FramePos)

    /** Raises every keyword's threshold by [delta] (e.g. +0.10 while TTS plays); 0 restores. */
    fun setThresholdBoost(delta: Float)

    /**
     * Whether [prepare] can take [k]: the engine knows how to spell every way it is said. Keywords made at run time
     * (Rscribe T8.5: the register's assets near the scouter) are checked here first, so one odd id can't fail a set.
     */
    fun canSpell(k: Keyword): Boolean = true
}

/** Sample rate every engine consumes. */
const val KWS_SAMPLE_RATE = 16_000
