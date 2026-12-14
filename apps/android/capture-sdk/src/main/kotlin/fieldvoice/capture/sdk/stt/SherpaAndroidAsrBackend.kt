package fieldvoice.capture.sdk.stt

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.sherpa.AsrBackend
import fieldvoice.wakeword.sherpa.AsrResult
import fieldvoice.wakeword.sherpa.AsrStream
import fieldvoice.wakeword.sherpa.SherpaAsrConfig
import fieldvoice.wakeword.sherpa.SherpaAsrModelFiles

/**
 * Android [AsrBackend] on the sherpa-onnx AAR's Kotlin API (draft STT, T5.16). Loads from files, like
 * the wake word (no AssetManager). Endpointing off: one stream per Session, times from its start.
 */
class SherpaAndroidAsrBackend(files: SherpaAsrModelFiles, config: SherpaAsrConfig = SherpaAsrConfig()) : AsrBackend {
    init {
        val missing = files.missing()
        require(missing.isEmpty()) { "STT model files missing: $missing" }
    }

    private val recognizer = OnlineRecognizer(
        config = OnlineRecognizerConfig(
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
            enableEndpoint = false,
            decodingMethod = config.decodingMethod,
        ),
    )

    override fun createStream(): AsrStream {
        val s = recognizer.createStream()
        return object : AsrStream {
            override fun acceptWaveform(samples: FloatArray) = s.acceptWaveform(samples, KWS_SAMPLE_RATE)
            override fun inputFinished() = s.inputFinished()
            override fun isReady() = recognizer.isReady(s)
            override fun decode() = recognizer.decode(s)
            override fun result(): AsrResult {
                val r = recognizer.getResult(s)
                return AsrResult(r.tokens, r.timestamps, r.ysProbs)
            }
            override fun close() = s.release()
        }
    }

    override fun close() = recognizer.release()
}
