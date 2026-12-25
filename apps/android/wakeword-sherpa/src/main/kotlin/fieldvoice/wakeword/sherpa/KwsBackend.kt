package fieldvoice.wakeword.sherpa

import java.io.File

/**
 * The few sherpa-onnx `KeywordSpotter` calls the engine needs, behind a port.
 *
 * sherpa-onnx ships two different bindings with the same class names: a Kotlin API inside the
 * Android AAR and a Java API in `sherpa-onnx-jvm` (+ host native jars). They can't share one
 * classpath, so this module stays pure JVM and each side implements the port: the Android one
 * in `capture-sdk`, the host one in this module's tests.
 */
interface KwsBackend : AutoCloseable {
    /** [keywords]: sherpa lines (`tokens :boost #threshold @label`) joined with `/`. */
    fun createStream(keywords: String): KwsStream
}

interface KwsStream : AutoCloseable {
    /** Samples in [-1, 1] at 16 kHz; the whole array is consumed. */
    fun acceptWaveform(samples: FloatArray)
    fun isReady(): Boolean
    fun decode()
    /** The keyword label (`@label`) if the last decode fired, else null. */
    fun keyword(): KwsHit?
    /** Required after a hit; also drops state on a gap. */
    fun reset()
}

/** [timestamps]: seconds of each token, relative to the decoder's last (possibly automatic) reset. */
class KwsHit(val label: String, val timestamps: FloatArray)

/** Tuning shared by both backends (sherpa `KeywordSpotterConfig`). */
data class SherpaKwsConfig(
    val numThreads: Int = 1,
    val maxActivePaths: Int = 16,
    /** Blank frames (40 ms each) needed after the last token; trades latency for false triggers (08 §11 item 2). */
    val numTrailingBlanks: Int = 1,
    val provider: String = "cpu",
)

/**
 * Files of one sherpa KWS transducer model, as laid out by `tools/fetch-models.sh`.
 * [keywordsFile] is the spotter's default keyword list; we keep it empty because sherpa adds its
 * entries to every stream, and each [fieldvoice.wakeword.api.KeywordSet] brings its own.
 */
data class SherpaModelFiles(
    val modelId: String,
    val encoder: File,
    val decoder: File,
    val joiner: File,
    val tokens: File,
    val keywordsFile: File,
) {
    val all: List<File> get() = listOf(encoder, decoder, joiner, tokens, keywordsFile)
    fun missing(): List<File> = all.filterNot { it.isFile }

    companion object {
        const val GIGASPEECH_3_3M = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"

        /**
         * The pilot model: int8 encoder and joiner, fp32 decoder (the int8 encoder of the
         * `-mobile` tarball crashes in onnxruntime with sherpa-onnx 2.0.4; see 13-progress T1.9).
         */
        fun gigaspeech(dir: File) = SherpaModelFiles(
            modelId = "$GIGASPEECH_3_3M/int8",
            encoder = File(dir, "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"),
            decoder = File(dir, "decoder-epoch-12-avg-2-chunk-16-left-64.onnx"),
            joiner = File(dir, "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"),
            tokens = File(dir, "tokens.txt"),
            keywordsFile = File(dir, "keywords-empty.txt"),
        )
    }
}
