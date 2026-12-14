package fieldvoice.wakeword.sherpa

import fieldvoice.wakeword.api.DraftAsr
import fieldvoice.wakeword.api.DraftTranscript
import fieldvoice.wakeword.api.DraftWord
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import java.io.File
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * The few sherpa-onnx `OnlineRecognizer` calls the draft engine needs, behind a port: the Android AAR
 * and `sherpa-onnx-jvm` define the same class names with different APIs (see [KwsBackend]).
 * Endpointing is off, so one stream covers the whole Session and token times are from its start.
 */
interface AsrBackend : AutoCloseable {
    fun createStream(): AsrStream
}

interface AsrStream : AutoCloseable {
    /** Samples in [-1, 1] at 16 kHz; the whole array is consumed. */
    fun acceptWaveform(samples: FloatArray)
    /** No more audio: the decoder may flush its last frames. */
    fun inputFinished()
    fun isReady(): Boolean
    fun decode()
    fun result(): AsrResult
}

/**
 * [tokens]: BPE pieces as the model emits them (a word starts with `▁`, or a space once sherpa has
 * mapped it); [timestamps]: seconds from the stream start where each was emitted; [logProbs]: each
 * token's log probability, or empty.
 */
class AsrResult(val tokens: Array<String>, val timestamps: FloatArray, val logProbs: FloatArray)

/** Tuning shared by both backends (sherpa `OnlineRecognizerConfig`). */
data class SherpaAsrConfig(
    val numThreads: Int = 2,
    val decodingMethod: String = "greedy_search",
    val provider: String = "cpu",
)

/** Files of one sherpa streaming transducer, as `tools/fetch-models.sh` lays them out under `models/stt/<name>`. */
data class SherpaAsrModelFiles(
    val modelId: String,
    val encoder: File,
    val decoder: File,
    val joiner: File,
    val tokens: File,
) {
    val all: List<File> get() = listOf(encoder, decoder, joiner, tokens)
    fun missing(): List<File> = all.filterNot { it.isFile }

    companion object {
        /** icefall streaming zipformer, 20M parameters, LibriSpeech (Apache-2.0). */
        const val ZIPFORMER_EN_20M = "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17"
        /** icefall streaming zipformer, ~70M parameters, LibriSpeech (Apache-2.0); chunk 16, left context 128. */
        const val ZIPFORMER_EN_2023_06_26 = "sherpa-onnx-streaming-zipformer-en-2023-06-26"

        /**
         * NVIDIA NeMo FastConformer hybrid streaming (480 ms lookahead), transducer head, int8 (CC-BY-4.0:
         * attribution). Trained on LibriSpeech, Fisher, Switchboard, WSJ, VCTK, VoxPopuli, MLS, Common Voice, ...
         */
        const val NEMO_FASTCONFORMER_EN_480MS = "sherpa-onnx-nemo-streaming-fast-conformer-transducer-en-480ms-int8"

        fun zipformerEn20M(dir: File) = int8(ZIPFORMER_EN_20M, dir, "epoch-99-avg-1")
        fun nemoFastConformerEn480ms(dir: File) = SherpaAsrModelFiles(
            modelId = NEMO_FASTCONFORMER_EN_480MS,
            encoder = File(dir, "encoder.int8.onnx"),
            decoder = File(dir, "decoder.int8.onnx"),
            joiner = File(dir, "joiner.int8.onnx"),
            tokens = File(dir, "tokens.txt"),
        )
        fun zipformerEn20230626(dir: File) = int8(ZIPFORMER_EN_2023_06_26, dir, "epoch-99-avg-1-chunk-16-left-128")

        /**
         * The model the app ships (T5.16, picked from evals/draft-stt/report.json: clean WER 0.27 against
         * 0.38 and 0.51 for the zipformers, at 137 MB against 71 and 44).
         */
        const val PILOT = NEMO_FASTCONFORMER_EN_480MS
        fun pilot(dir: File) = nemoFastConformerEn480ms(dir)

        /** Every model the host eval measures, by directory name. */
        val CANDIDATES: Map<String, (File) -> SherpaAsrModelFiles> = mapOf(
            ZIPFORMER_EN_20M to ::zipformerEn20M,
            ZIPFORMER_EN_2023_06_26 to ::zipformerEn20230626,
            NEMO_FASTCONFORMER_EN_480MS to ::nemoFastConformerEn480ms,
        )

        private fun int8(name: String, dir: File, stem: String) = SherpaAsrModelFiles(
            modelId = "$name/int8",
            encoder = File(dir, "encoder-$stem.int8.onnx"),
            decoder = File(dir, "decoder-$stem.int8.onnx"),
            joiner = File(dir, "joiner-$stem.int8.onnx"),
            tokens = File(dir, "tokens.txt"),
        )
    }
}

/**
 * [DraftAsr] on a sherpa-onnx streaming transducer (T5.16). One stream gets [LEAD_PADDING_MS] of
 * silence, the Session's audio in 200 ms blocks (as it was captured), then [TAIL_PADDING_MS] of silence
 * and `inputFinished`. Without the lead the models drop a word that starts at sample 0; without a long
 * enough tail the 480 ms-lookahead model cuts the last word (both measured on the replay clips, T5.16).
 * Word times have the lead taken off, so they are positions in the Session audio. BPE pieces are joined into words; a word starts at its first piece's
 * time and ends where the next word starts (the last one [LAST_WORD_MS] after its last piece, within
 * the audio). Confidence is the geometric mean of the pieces' probabilities.
 */
class SherpaDraftAsr(
    private val backend: AsrBackend,
    override val modelId: String,
    private val nanoTime: () -> Long = System::nanoTime,
) : DraftAsr {
    override val id: String = ENGINE_ID

    override fun transcribe(pcm: ShortArray): DraftTranscript {
        val t0 = nanoTime()
        val result = backend.createStream().use { s ->
            s.acceptWaveform(FloatArray(LEAD_PADDING_MS * KWS_SAMPLE_RATE / 1000))
            val block = FloatArray(BLOCK_FRAMES)
            var at = 0
            while (at < pcm.size) {
                val n = min(BLOCK_FRAMES, pcm.size - at)
                val buf = if (n == BLOCK_FRAMES) block else FloatArray(n)
                for (i in 0 until n) buf[i] = pcm[at + i] / 32_768f
                s.acceptWaveform(buf)
                at += n
                while (s.isReady()) s.decode()
            }
            s.acceptWaveform(FloatArray(TAIL_PADDING_MS * KWS_SAMPLE_RATE / 1000))
            s.inputFinished()
            while (s.isReady()) s.decode()
            s.result()
        }
        val audioMs = pcm.size * 1000L / KWS_SAMPLE_RATE
        val words = words(result, audioMs, offsetMs = LEAD_PADDING_MS.toLong())
        return DraftTranscript(
            text = words.joinToString(" ") { it.w },
            words = words,
            engine = id,
            modelId = modelId,
            audioMs = audioMs,
            computeMs = (nanoTime() - t0) / 1_000_000,
        )
    }

    override fun close() = backend.close()

    companion object {
        const val ENGINE_ID = "sherpa-onnx-asr"
        const val BLOCK_FRAMES = 3_200
        const val LEAD_PADDING_MS = 500
        const val TAIL_PADDING_MS = 1_500
        const val LAST_WORD_MS = 300L

        /** Pieces → words. A piece starting with `▁` or a space opens a word; the rest continue it. */
        /** [offsetMs]: audio fed before the Session's first sample (subtracted from every time). */
        fun words(r: AsrResult, audioMs: Long, offsetMs: Long = 0): List<DraftWord> {
            class Acc(val start: Float, val text: StringBuilder, var lastAt: Float, var logSum: Double, var n: Int)
            val acc = ArrayList<Acc>()
            for (k in r.tokens.indices) {
                val piece = r.tokens[k]
                val opens = piece.startsWith('▁') || piece.startsWith(' ')
                val text = piece.trimStart('▁', ' ')
                val at = r.timestamps.getOrElse(k) { acc.lastOrNull()?.lastAt ?: 0f }
                val lp = r.logProbs.getOrNull(k)?.toDouble()
                val cur = acc.lastOrNull()
                if (opens || cur == null) {
                    acc += Acc(at, StringBuilder(text), at, lp ?: 0.0, if (lp != null) 1 else 0)
                } else {
                    cur.text.append(text); cur.lastAt = at
                    if (lp != null) { cur.logSum += lp; cur.n++ }
                }
            }
            val kept = acc.filter { it.text.isNotEmpty() }
            return kept.mapIndexed { i, a ->
                val start = (ms(a.start) - offsetMs).coerceIn(0, audioMs)
                val end = ((if (i + 1 < kept.size) ms(kept[i + 1].start) else ms(a.lastAt) + LAST_WORD_MS) - offsetMs)
                    .coerceIn(start, max(start, audioMs))
                DraftWord(
                    w = a.text.toString().lowercase(),
                    startMs = start,
                    endMs = end,
                    conf = if (a.n == 0) null else exp(a.logSum / a.n).toFloat().coerceIn(0f, 1f),
                )
            }
        }

        private fun ms(seconds: Float): Long = (seconds * 1000.0).roundToLong()
    }
}
