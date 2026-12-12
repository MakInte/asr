package fieldvoice.wakeword.sherpa

import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.VadConfig
import fieldvoice.wakeword.api.VadDecision
import fieldvoice.wakeword.api.VadTransition
import fieldvoice.wakeword.api.VoiceActivityDetector
import java.io.File

/**
 * The one sherpa-onnx `Vad` call the detector needs: `compute(window)` → speech probability.
 * Like [KwsBackend], each side implements it on its own binding (Android: capture-sdk; host: tests).
 * The model keeps its recurrent state between calls; [reset] drops it.
 */
interface VadBackend : AutoCloseable {
    /** Probability that [window] (exactly [SileroVad.WINDOW_FRAMES] samples in [-1, 1]) is speech. */
    fun probability(window: FloatArray): Float
    fun reset()
}

/**
 * Silero VAD (08 §1.4, §4.3) on sherpa-onnx. The probability comes from the model; the
 * speech/no-speech decision is [VadDecision] (Silero's rule, but with exact frames). Feeds any
 * block size, re-blocked into 512-frame windows aligned to the first frame after a reset.
 */
class SileroVad(
    private val backend: VadBackend,
    config: VadConfig = VadConfig(),
    override val modelId: String = SILERO_V4,
) : VoiceActivityDetector {
    override val id: String = ENGINE_ID
    override val windowFrames: Int = WINDOW_FRAMES

    private val decision = VadDecision(config, WINDOW_FRAMES)
    private val window = FloatArray(WINDOW_FRAMES)
    private var filled = 0
    private var windowStart = 0L
    private var next: Long? = null

    /** Probability of the last window (for meters and tests). */
    var lastProbability = 0f; private set

    override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<VadTransition> {
        require(off >= 0 && frames >= 0 && off + frames <= pcm.size) { "bad range off=$off frames=$frames size=${pcm.size}" }
        if (frames == 0) return emptyList()
        if (next != firstFrame.value) restartAt(firstFrame.value)
        var out: MutableList<VadTransition>? = null
        for (i in 0 until frames) {
            window[filled++] = pcm[off + i] / 32_768f
            if (filled == WINDOW_FRAMES) {
                lastProbability = backend.probability(window)
                decision.window(windowStart, lastProbability)?.let { (out ?: ArrayList<VadTransition>(1).also { l -> out = l }) += it }
                windowStart += WINDOW_FRAMES
                filled = 0
            }
        }
        next = firstFrame.value + frames
        return out ?: emptyList()
    }

    override fun isSpeech(): Boolean = decision.speaking

    override fun reset() {
        next = null
        filled = 0
        decision.reset()
        backend.reset()
    }

    override fun close() = backend.close()

    private fun restartAt(frame: Long) {
        reset()
        windowStart = frame
    }

    companion object {
        const val ENGINE_ID = "silero-vad"
        /** Silero v4 window at 16 kHz (v5 needs 512 + 64 context; sherpa's v4 file takes plain 512). */
        const val WINDOW_FRAMES = 512
        const val SILERO_V4 = "silero_vad.onnx/v4"

        /** The pilot model file, as laid out by `tools/fetch-models.sh`. */
        fun modelFile(modelsDir: File) = File(modelsDir, "vad/silero_vad.onnx")
    }
}
