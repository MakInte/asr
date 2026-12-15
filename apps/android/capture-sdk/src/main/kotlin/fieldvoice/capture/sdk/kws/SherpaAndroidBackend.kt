package fieldvoice.capture.sdk.kws

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.sherpa.KwsBackend
import fieldvoice.wakeword.sherpa.KwsHit
import fieldvoice.wakeword.sherpa.KwsStream
import fieldvoice.wakeword.sherpa.SherpaKwsConfig
import fieldvoice.wakeword.sherpa.SherpaKwsEngine
import fieldvoice.wakeword.sherpa.SherpaModelFiles
import java.io.File

/**
 * Android [KwsBackend] on the sherpa-onnx AAR's Kotlin API (T1.9). Loads the model from files
 * (no AssetManager): the models are not bundled in the APK; measurement builds read them from
 * [File] paths laid out like `tools/fetch-models.sh` output (e.g. pushed under filesDir).
 */
class SherpaAndroidBackend(files: SherpaModelFiles, config: SherpaKwsConfig = SherpaKwsConfig()) : KwsBackend {
    init {
        val missing = files.missing()
        require(missing.isEmpty()) { "KWS model files missing: $missing" }
    }

    private val spotter = KeywordSpotter(
        config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = KWS_SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = files.encoder.path, decoder = files.decoder.path, joiner = files.joiner.path,
                ),
                tokens = files.tokens.path,
                numThreads = config.numThreads,
                provider = config.provider,
                debug = false,
            ),
            maxActivePaths = config.maxActivePaths,
            keywordsFile = files.keywordsFile.path,
            numTrailingBlanks = config.numTrailingBlanks,
        ),
    )

    override fun createStream(keywords: String): KwsStream {
        val s = spotter.createStream(keywords)
        check(s.ptr != 0L) { "sherpa rejected keywords (unknown token?): $keywords" }
        return object : KwsStream {
            override fun acceptWaveform(samples: FloatArray) = s.acceptWaveform(samples, KWS_SAMPLE_RATE)
            override fun isReady() = spotter.isReady(s)
            override fun decode() = spotter.decode(s)
            override fun keyword(): KwsHit? {
                val r = spotter.getResult(s)
                return if (r.keyword.isEmpty()) null else KwsHit(r.keyword, r.timestamps)
            }
            override fun reset() = spotter.reset(s)
            override fun close() = s.release()
        }
    }

    override fun close() = spotter.release()

    companion object {
        /** The pilot engine from a model directory (08 §1.4). */
        fun engine(modelDir: File, config: SherpaKwsConfig = SherpaKwsConfig()): SherpaKwsEngine {
            val files = SherpaModelFiles.gigaspeech(modelDir)
            // Decodes are counted for the bench sampler (T1.10, KwsDecodeCounter).
            return SherpaKwsEngine(SherpaAndroidBackend(files, config).counted(), files.modelId)
        }
    }
}
