package fieldvoice.core.model.review

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * `GET /sessions/{sid}/transcript` and the body of `POST /sessions/{sid}/submit` (openapi
 * `SessionTranscript`, Rscribe T7.5). Decode with FieldVoiceJson.
 */
@Serializable
data class SessionTranscript(
    val sessionId: String,
    val state: String,
    val stage: String? = null,
    val transcript: Transcript,
    val verified: Transcript? = null,
    val verification: TranscriptVerification,
    val lowConfidence: Double = TranscriptTokens.LOW_CONFIDENCE,
)

@Serializable
data class TranscriptVerification(
    val status: VerifyStatus,
    val dueAt: String? = null,
    val mode: String? = null,
    val submittedAt: String? = null,
    val photoIds: List<String> = emptyList(),
)

@Serializable
enum class VerifyStatus {
    /** The org asks for no check, or the session predates checks. */
    @SerialName("not_required") NOT_REQUIRED,
    /** The report waits for this check until `due_at`. */
    @SerialName("awaiting") AWAITING,
    /** Urgent: already extracted; a check now makes the report again from the checked words. */
    @SerialName("pending_after") PENDING_AFTER,
    @SerialName("verified") VERIFIED,
    /** Used as heard after `due_at`; correct the report instead. */
    @SerialName("timed_out") TIMED_OUT,
    ;

    /** A check would still be taken. */
    val open: Boolean get() = this == AWAITING || this == PENDING_AFTER
}

/** `POST /sessions/{sid}/submit`. Both lists are always sent (FieldVoiceJson drops defaults). */
@Serializable
data class SubmitRequest(
    val verifiedText: String,
    val wordEdits: List<WordEdit>,
    val photoIds: List<String>,
)

/** Words `[fromWord, toWord)` of machine segment [segment] become [text] (empty deletes them). */
@Serializable
data class WordEdit(val segment: Int, val fromWord: Int, val toWord: Int, val text: String)

/**
 * The scouter's check of a machine transcript (T7.6), as the phone holds it while they edit: the
 * server's segments and one replacement per edited word. Pure; the screen and the voice path build on it.
 *
 * Words are counted as the server counts them: a segment's text split on whitespace
 * ([TranscriptTokens.split]), so [edits] and [text] match what `submitSession` recomputes
 * (verification.py `apply_edits` and `joined`), and the server's `verified_text_mismatch` can't happen
 * for a check made here.
 */
data class TranscriptCheck(
    val transcript: Transcript,
    /** Below this a word is underlined (the server's `low_confidence`). */
    val lowConfidence: Double = TranscriptTokens.LOW_CONFIDENCE,
    /** (segment idx, word index) → its replacement; "" deletes the word. */
    val replaced: Map<WordKey, String> = emptyMap(),
) {
    data class WordKey(val segment: Int, val word: Int)

    /** One word as the screen shows it. */
    data class CheckWord(
        val key: WordKey,
        /** What the machine heard. */
        val heard: String,
        /** What will be sent: [heard], or the scouter's replacement ("" when deleted). */
        val text: String,
        val low: Boolean,
        val edited: Boolean,
    )

    /** Every word, segment by segment, in order. */
    val words: List<List<CheckWord>> by lazy {
        transcript.segments.map { seg ->
            TranscriptTokens.of(seg).map { t ->
                val key = WordKey(seg.idx, t.index)
                val r = replaced[key]
                CheckWord(key, t.text, r ?: t.text, low = t.conf != null && t.conf < lowConfidence, edited = r != null)
            }
        }
    }

    val lowCount: Int get() = words.sumOf { s -> s.count { it.low && !it.edited } }

    /**
     * [key]'s word replaced by [text] (trimmed; blank deletes it, several words are fine). Setting it
     * back to what was heard drops the edit. An unknown word changes nothing.
     */
    fun replace(key: WordKey, text: String): TranscriptCheck {
        val heard = words.asSequence().flatten().firstOrNull { it.key == key }?.heard ?: return this
        val t = TranscriptTokens.split(text).joinToString(" ")
        return copy(replaced = if (t == heard) replaced - key else replaced + (key to t))
    }

    /** Every edit undone. */
    fun reset(): TranscriptCheck = copy(replaced = emptyMap())

    /** The edits for `submitSession`, in segment and word order; one word each, so none overlap. */
    val edits: List<WordEdit>
        get() = replaced.entries
            .sortedWith(compareBy({ it.key.segment }, { it.key.word }))
            .map { (k, v) -> WordEdit(k.segment, k.word, k.word + 1, v) }

    /** The checked text: each segment's words after the edits, joined with single spaces (server `joined`). */
    val text: String
        get() = words.map { seg -> seg.flatMap { TranscriptTokens.split(it.text) }.joinToString(" ") }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()

    fun request(photoIds: List<String>) = SubmitRequest(text, edits, photoIds)

    companion object {
        fun of(t: SessionTranscript) = TranscriptCheck(t.transcript, t.lowConfidence)
    }
}
