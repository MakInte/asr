package fieldvoice.capture.sdk.kws

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.VadConfig
import fieldvoice.wakeword.sherpa.SileroVad
import fieldvoice.wakeword.sherpa.VadBackend
import java.io.File

/**
 * Android [VadBackend] on the sherpa-onnx AAR's `Vad` (T3.1): only `compute()` is used, the decision
 * is [SileroVad]'s. Loads the Silero v4 file from a path (no AssetManager), like [SherpaAndroidBackend].
 */
class SherpaAndroidVad(model: File) : VadBackend {
    init {
        require(model.isFile) { "VAD model file missing: $model" }
    }

    private val vad = Vad(
        assetManager = null,
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = model.path, windowSize = SileroVad.WINDOW_FRAMES),
            sampleRate = KWS_SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        ),
    )

    override fun probability(window: FloatArray): Float = vad.compute(window)
    override fun reset() = vad.reset()
    override fun close() = vad.release()

    companion object {
        /** The pilot VAD from the models directory laid out by `tools/fetch-models.sh` (`<dir>/vad/silero_vad.onnx`). */
        fun detector(modelsDir: File, config: VadConfig = VadConfig()): SileroVad =
            SileroVad(SherpaAndroidVad(SileroVad.modelFile(modelsDir)), config)
    }
}
