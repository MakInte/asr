package fieldvoice.wakeword.api

import kotlinx.serialization.Serializable

/**
 * On-device draft speech-to-text (T5.16, 08 §1.4, 03 §5.3): a rough transcript of one finished
 * Session, shown while offline or until the server's transcript arrives. The server transcript stays
 * authoritative and never trusts this one.
 *
 * Fed only a Session's evidence audio, never the idle stream (10 §4, "No draft STT on idle audio").
 * Blocking and CPU-heavy: call it on a background thread, never the capture thread.
 */
interface DraftAsr : AutoCloseable {
    /** "sherpa-onnx-asr". */
    val id: String
    /** Exact model id, e.g. "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/int8". */
    val modelId: String

    /** [pcm]: 16 kHz mono PCM16 of one Session, on its own timeline (word times are positions in it). */
    fun transcribe(pcm: ShortArray): DraftTranscript
}

/** [computeMs]: wall time [DraftAsr.transcribe] took; [rtf] = compute / audio (below 1 is faster than real time). */
data class DraftTranscript(
    val text: String,
    val words: List<DraftWord>,
    val engine: String,
    val modelId: String,
    val audioMs: Long,
    val computeMs: Long,
) {
    val rtf: Double get() = if (audioMs == 0L) 0.0 else computeMs.toDouble() / audioMs
}

/** One word: lower case, times in ms on the Session timeline; [conf] in (0, 1] when the engine gives one. */
@Serializable
data class DraftWord(val w: String, val startMs: Long, val endMs: Long, val conf: Float? = null)

/**
 * Word error rate for the draft STT eval (T5.16): (substitutions + deletions + insertions) / reference
 * words, after [normalize]. Numbers are compared as written, so references spell them out ("ten forty").
 */
object WordErrorRate {
    /** Lower case; apostrophes kept inside words ("that's"); everything else that isn't a letter or digit splits. */
    fun normalize(text: String): List<String> =
        text.lowercase().replace('’', '\'')
            .split(Regex("[^a-z0-9']+"))
            .map { it.trim('\'') }
            .filter { it.isNotEmpty() }

    data class Counts(val substitutions: Int, val deletions: Int, val insertions: Int, val referenceWords: Int) {
        val errors: Int get() = substitutions + deletions + insertions
        val wer: Double get() = if (referenceWords == 0) (if (errors == 0) 0.0 else 1.0) else errors.toDouble() / referenceWords
        operator fun plus(o: Counts) = Counts(substitutions + o.substitutions, deletions + o.deletions, insertions + o.insertions, referenceWords + o.referenceWords)

        companion object { val ZERO = Counts(0, 0, 0, 0) }
    }

    fun counts(reference: String, hypothesis: String): Counts = counts(normalize(reference), normalize(hypothesis))

    /** Levenshtein alignment over words; ties prefer a substitution, then a deletion. */
    fun counts(ref: List<String>, hyp: List<String>): Counts {
        // cost[i][j] for ref[0, i) vs hyp[0, j), with the operation counts of one cheapest path.
        val n = ref.size
        val m = hyp.size
        val cost = Array(n + 1) { IntArray(m + 1) }
        val op = Array(n + 1) { ByteArray(m + 1) } // 0 match/sub, 1 deletion, 2 insertion
        for (i in 1..n) { cost[i][0] = i; op[i][0] = 1 }
        for (j in 1..m) { cost[0][j] = j; op[0][j] = 2 }
        for (i in 1..n) for (j in 1..m) {
            val diag = cost[i - 1][j - 1] + if (ref[i - 1] == hyp[j - 1]) 0 else 1
            val del = cost[i - 1][j] + 1
            val ins = cost[i][j - 1] + 1
            when {
                diag <= del && diag <= ins -> { cost[i][j] = diag; op[i][j] = 0 }
                del <= ins -> { cost[i][j] = del; op[i][j] = 1 }
                else -> { cost[i][j] = ins; op[i][j] = 2 }
            }
        }
        var i = n; var j = m; var s = 0; var d = 0; var ins = 0
        while (i > 0 || j > 0) {
            when (op[i][j].toInt()) {
                0 -> { if (ref[i - 1] != hyp[j - 1]) s++; i--; j-- }
                1 -> { d++; i-- }
                else -> { ins++; j-- }
            }
        }
        return Counts(s, d, ins, n)
    }
}
