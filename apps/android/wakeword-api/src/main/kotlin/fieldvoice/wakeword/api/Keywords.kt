package fieldvoice.wakeword.api

/** What a keyword does when it fires (08 §4.4). */
enum class KeywordRole { START, END, CANCEL, CONTINUE, URGENT_HINT, PAUSE, CONFIRM, CHANGE, REPEAT, LATER, DETAILS }

/**
 * One phrase an engine listens for.
 *
 * [id] is stable and goes on the wire as `keyword_id` (`<role>.<name>`, no whitespace).
 * [tokens] is an engine-specific override (sherpa: BPE pieces); engines normally look tokens up
 * in their own build-time table, so configs stay engine-neutral.
 */
data class Keyword(
    val id: String,
    val role: KeywordRole,
    val phrase: String,
    val tokens: String? = null,
    val locale: String = "en-US",
    /** Trigger threshold, 0..1. sherpa's default keywordsThreshold is 0.25. */
    val threshold: Float = 0.25f,
    /** Boost for the phrase's path in the decoder. sherpa's default keywordsScore is 1.5. */
    val boost: Float = 1.5f,
    /** For CHANGE: the field it edits ("location", "severity", …). */
    val slot: String? = null,
) {
    init {
        require(ID.matches(id)) { "keyword id '$id' must match $ID" }
        require(phrase.isNotBlank()) { "keyword $id has a blank phrase" }
        require(threshold in 0f..1f) { "keyword $id threshold $threshold not in 0..1" }
    }

    private companion object { val ID = Regex("[a-z_]+\\.[a-z0-9_]+") }
}

/** Keywords that are active together, as one engine stream (08 §4.4). */
data class KeywordSet(val name: String, val keywords: List<Keyword>) {
    init {
        require(name.isNotBlank()) { "keyword set name is blank" }
        val dup = keywords.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(dup.isEmpty()) { "keyword set $name repeats ids $dup" }
    }
}

/**
 * The US-English pilot sets (ADR-0001, 08 §4.4). Phrases follow 03 §2: a two-word-plus,
 * unusual wake phrase; end phrases nobody says mid-sentence by accident. Thresholds are
 * starting points; M1 tunes them from shift logs.
 */
object PilotKeywordSets {
    val START = Keyword("start.hey_fieldnote", KeywordRole.START, "hey field note")
    val END_REPORT = Keyword("end.end_report", KeywordRole.END, "end report")
    val OVER_AND_OUT = Keyword("end.over_and_out", KeywordRole.END, "over and out")
    val CANCEL = Keyword("cancel.cancel_report", KeywordRole.CANCEL, "cancel report", threshold = 0.35f)
    val URGENT = Keyword("urgent.urgent", KeywordRole.URGENT_HINT, "urgent")
    val CONTINUE = Keyword("continue.continue", KeywordRole.CONTINUE, "continue")
    val CONFIRM = Keyword("confirm.confirm", KeywordRole.CONFIRM, "confirm")
    val CHANGE_LOCATION = Keyword("change.location", KeywordRole.CHANGE, "change location", slot = "location")
    val REPEAT = Keyword("repeat.repeat", KeywordRole.REPEAT, "repeat")
    val LATER = Keyword("later.later", KeywordRole.LATER, "later")
    val DETAILS = Keyword("details.details", KeywordRole.DETAILS, "details")

    val IDLE = KeywordSet("idle", listOf(START))
    val RECORDING = KeywordSet("recording", listOf(END_REPORT, OVER_AND_OUT, CANCEL, URGENT))
    val CLOSING = KeywordSet("closing", listOf(CONTINUE, START, CANCEL))
    val REVIEW = KeywordSet("review", listOf(CONFIRM, CHANGE_LOCATION, CANCEL, REPEAT, LATER, DETAILS))

    val ALL: List<KeywordSet> = listOf(IDLE, RECORDING, CLOSING, REVIEW)

    /** Every distinct keyword across [ALL]. */
    val keywords: List<Keyword> get() = ALL.flatMap { it.keywords }.distinctBy { it.id }
}
