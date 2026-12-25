package fieldvoice.wakeword.sherpa

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE

/** Host [KwsBackend] on sherpa-onnx's Java API (`sherpa-onnx-jvm` + host native jar). Test fixtures only. */
class SherpaJvmBackend(files: SherpaModelFiles, config: SherpaKwsConfig = SherpaKwsConfig()) : KwsBackend {
    private val spotter = KeywordSpotter(
        KeywordSpotterConfig.builder()
            .setFeatureConfig(FeatureConfig.builder().setSampleRate(KWS_SAMPLE_RATE).setFeatureDim(80).build())
            .setOnlineModelConfig(
                OnlineModelConfig.builder()
                    .setTransducer(
                        OnlineTransducerModelConfig.builder()
                            .setEncoder(files.encoder.path).setDecoder(files.decoder.path).setJoiner(files.joiner.path)
                            .build(),
                    )
                    .setTokens(files.tokens.path)
                    .setNumThreads(config.numThreads)
                    .setProvider(config.provider)
                    .setDebug(false)
                    .build(),
            )
            .setMaxActivePaths(config.maxActivePaths)
            .setNumTrailingBlanks(config.numTrailingBlanks)
            .setKeywordsFile(files.keywordsFile.path)
            .build(),
    )

    override fun createStream(keywords: String): KwsStream {
        val s: OnlineStream = spotter.createStream(keywords)
        check(s.ptr != 0L) { "sherpa rejected keywords (unknown token?): $keywords" }
        return object : KwsStream {
            override fun acceptWaveform(samples: FloatArray) = s.acceptWaveform(samples, KWS_SAMPLE_RATE)
            override fun isReady() = spotter.isReady(s)
            override fun decode() = spotter.decode(s)
            override fun keyword(): KwsHit? {
                val r = spotter.getResult(s)
                return if (r.keyword.isNullOrEmpty()) null else KwsHit(r.keyword, r.timestamps ?: FloatArray(0))
            }
            override fun reset() = spotter.reset(s)
            override fun close() = s.release()
        }
    }

    override fun close() = spotter.release()
}

/** Host [VadBackend] on sherpa-onnx's Java `Vad` (Silero v4 file). Test fixtures only. */
class SherpaJvmVadBackend(model: java.io.File) : VadBackend {
    private val vad = com.k2fsa.sherpa.onnx.Vad(
        com.k2fsa.sherpa.onnx.VadModelConfig.builder()
            .setSileroVadModelConfig(
                com.k2fsa.sherpa.onnx.SileroVadModelConfig.builder()
                    .setModel(model.path).setWindowSize(SileroVad.WINDOW_FRAMES).build(),
            )
            .setSampleRate(KWS_SAMPLE_RATE).setNumThreads(1).setProvider("cpu").setDebug(false)
            .build(),
    )

    override fun probability(window: FloatArray): Float = vad.compute(window)
    override fun reset() = vad.reset()
    override fun close() = vad.release()
}

/** Host [AsrBackend] on sherpa-onnx's Java `OnlineRecognizer` (draft STT, T5.16). Test fixtures only. */
class SherpaJvmAsrBackend(files: SherpaAsrModelFiles, config: SherpaAsrConfig = SherpaAsrConfig()) : AsrBackend {
    private val recognizer = com.k2fsa.sherpa.onnx.OnlineRecognizer(
        com.k2fsa.sherpa.onnx.OnlineRecognizerConfig.builder()
            .setFeatureConfig(FeatureConfig.builder().setSampleRate(KWS_SAMPLE_RATE).setFeatureDim(80).build())
            .setOnlineModelConfig(
                OnlineModelConfig.builder()
                    .setTransducer(
                        OnlineTransducerModelConfig.builder()
                            .setEncoder(files.encoder.path).setDecoder(files.decoder.path).setJoiner(files.joiner.path)
                            .build(),
                    )
                    .setTokens(files.tokens.path)
                    .setNumThreads(config.numThreads)
                    .setProvider(config.provider)
                    .setDebug(false)
                    .build(),
            )
            .setDecodingMethod(config.decodingMethod)
            .setEnableEndpoint(false)
            .build(),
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
                return AsrResult(r.tokens ?: emptyArray(), r.timestamps ?: FloatArray(0), r.ysProbs ?: FloatArray(0))
            }
            override fun close() = s.release()
        }
    }

    override fun close() = recognizer.release()
}

/**
 * A sherpa-onnx Kitten TTS voice on the host (Rscribe T7.9's bundled-voice eval): the JVM jar's API, which the
 * Android modules can't compile against (the AAR defines the same class names).
 */
class SherpaJvmKittenTts(model: java.io.File, voices: java.io.File, tokens: java.io.File, lexicons: String, threads: Int) : AutoCloseable {
    private val tts = com.k2fsa.sherpa.onnx.OfflineTts(
        com.k2fsa.sherpa.onnx.OfflineTtsConfig.builder().setModel(
            com.k2fsa.sherpa.onnx.OfflineTtsModelConfig.builder().setNumThreads(threads).setDebug(false).setKitten(
                com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig.builder()
                    .setModel(model.path).setVoices(voices.path).setTokens(tokens.path).setLexicon(lexicons).build(),
            ).build(),
        ).build(),
    )

    /** [text] said by [speaker]: the samples (−1…1) and their rate. */
    fun generate(text: String, speaker: Int): Pair<FloatArray, Int> {
        val g = tts.generate(text, speaker, 1.0f)
        return g.samples to g.sampleRate
    }

    override fun close() = tts.release()
}
