package fieldvoice.wakeword.api

/** What a keyword does when it fires (08 §4.4). */
enum class KeywordRole { START, END, CANCEL, CONTINUE, URGENT_HINT, PAUSE, CONFIRM, CHANGE, REPEAT, LATER, DETAILS, ACK, COMMAND }

/**
 * One phrase an engine listens for.
 *
 * [id] is stable and goes on the wire as `keyword_id` (`<role>.<name>`, no whitespace).
 * [tokens] is an engine-specific override (sherpa: BPE pieces); engines normally look tokens up
 * in their own build-time table, so configs stay engine-neutral.
 * [sounds] is how the phrase is said, as words an engine can spell, when that isn't the [phrase] itself
 * ("okay rscribe" is said "okay are scribe" or "okay our scribe"); an engine listens for each, under the one [id].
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
    val sounds: List<String> = emptyList(),
) {
    init {
        require(ID.matches(id)) { "keyword id '$id' must match $ID" }
        require(phrase.isNotBlank()) { "keyword $id has a blank phrase" }
        require(threshold in 0f..1f) { "keyword $id threshold $threshold not in 0..1" }
        require(sounds.none { it.isBlank() }) { "keyword $id has a blank sound" }
    }

    /** What an engine listens for: [sounds], or the [phrase] when there are none. */
    val spoken: List<String> get() = sounds.ifEmpty { listOf(phrase) }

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
 * The US-English pilot sets (ADR-0001, 08 §4.4). Phrases follow 03 §2: two words or more,
 * nothing a worker says mid-sentence by accident. Chosen in T3.1 from the host replay on
 * synthetic voices with a noise floor, behind the VAD gate (evals/wakeword/report.json): single
 * words ("urgent", "later", "confirm", "details") fired on ordinary speech containing them, and
 * "hey field note", "end report", "over and out", "cancel report" were found for 1–5 of 12 voices. The wake phrase is **provisional** until M1's field noise gives
 * false accepts per hour (13 §6). Thresholds and boosts are config ([ListenTuning]).
 */
object PilotKeywordSets {
    /**
     * Rscribe T7.10: "okay Rscribe". The product name is said "are scribe", and the KWS model spells words, so the
     * keyword may listen for several spellings of it under one id; the spelling and the threshold are the pick of
     * WakePhraseEvalTest (evals/wakeword/rscribe-report.json): no false accept on speech, near-sounding lines
     * ("okay describe", "subscribe"), cab noise or radio chatter, and the best hit rate of the 30 candidates. Since
     * T8.5's 16 decoder paths that is "okay our scribe" alone at 0.2 (it was three spellings at 0.15 with 4 paths).
     * Synthetic voices and noise only: M1's scouter recordings re-pick it.
     */
    val START = Keyword(
        "start.okay_rscribe", KeywordRole.START, "okay rscribe", threshold = 0.2f,
        sounds = listOf("okay our scribe"),
    )
    /** The T3.1 wake phrase, still heard for one release so scouters used to it are not left talking to nothing. */
    val START_LEGACY = Keyword("start.okay_field_voice", KeywordRole.START, "okay field voice")
    val STOP_RECORDING = Keyword("end.stop_recording", KeywordRole.END, "stop recording")
    val FINISH_REPORT = Keyword("end.finish_report", KeywordRole.END, "finish report")
    /** CANCEL discards (24 h trash), so its threshold is higher (08 §4.4). */
    val CANCEL = Keyword("cancel.cancel_recording", KeywordRole.CANCEL, "cancel recording", threshold = 0.35f)
    val THIS_IS_URGENT = Keyword("urgent.this_is_urgent", KeywordRole.URGENT_HINT, "this is urgent")
    val URGENT_REPORT = Keyword("urgent.urgent_report", KeywordRole.URGENT_HINT, "urgent report")
    /** One word, but only live in the 3 s continue window (08 §2.2). */
    val CONTINUE = Keyword("continue.continue", KeywordRole.CONTINUE, "continue")
    /** Not bare "confirm": "can you confirm the address" to a colleague would confirm the report. */
    val CONFIRM = Keyword("confirm.yes_confirm", KeywordRole.CONFIRM, "yes confirm")
    val THATS_CORRECT = Keyword("confirm.thats_correct", KeywordRole.CONFIRM, "that's correct")
    val CHANGE_LOCATION = Keyword("change.location", KeywordRole.CHANGE, "change location", slot = "location")
    val WRONG_LOCATION = Keyword("change.wrong_location", KeywordRole.CHANGE, "wrong location", slot = "location")
    val REPEAT = Keyword("repeat.repeat_that", KeywordRole.REPEAT, "repeat that")
    val LATER = Keyword("later.ask_me_later", KeywordRole.LATER, "ask me later")
    val DETAILS = Keyword("details.more_details", KeywordRole.DETAILS, "more details")
    /**
     * Rscribe T7.17: acknowledging a dispatch message, heard only in the 10 s after the phone said one ([ACK]).
     * Picked on the host replay (evals/wakeword/report.json, 12 synthetic voices behind the VAD gate): "copy that"
     * 11/12, "understood" 9/12, "roger that" 7/12, "got it" 4/12 even at a low threshold (two short pieces), none
     * with a false accept on 24 min of field speech. "Ten four" (3 false accepts), "will do" and "I got it" were
     * dropped. Bare "copy" is said mid-sentence ("a copy of the map"); "understood" is one word but is live only
     * in the brief window, like "continue".
     */
    val GOT_IT = Keyword("ack.got_it", KeywordRole.ACK, "got it", threshold = 0.1f, boost = 2.5f)
    val COPY_THAT = Keyword("ack.copy_that", KeywordRole.ACK, "copy that")
    val ROGER_THAT = Keyword("ack.roger_that", KeywordRole.ACK, "roger that")
    val UNDERSTOOD = Keyword("ack.understood", KeywordRole.ACK, "understood")

    val IDLE = KeywordSet("idle", listOf(START, START_LEGACY))
    /**
     * Rscribe T8.5: the voice commands are heard in a report, so the scouter says them after the wake phrase ("okay
     * Rscribe, mark fixed"); idle talk never acts on a job. The register's assets near the scouter join this set at
     * run time ([VoiceCommandKeywords.asset]).
     */
    val RECORDING = KeywordSet(
        "recording",
        listOf(STOP_RECORDING, FINISH_REPORT, CANCEL, THIS_IS_URGENT, URGENT_REPORT) + VoiceCommandKeywords.ALL,
    )
    val CLOSING = KeywordSet("closing", listOf(CONTINUE, START, START_LEGACY, CANCEL))
    /** The voice review dialog (T4.4). START too: a wake during the dialog ends it and starts a report (08 §6.1). */
    val REVIEW = KeywordSet("review", listOf(START, START_LEGACY, CONFIRM, THATS_CORRECT, CHANGE_LOCATION, WRONG_LOCATION, CANCEL, REPEAT, LATER, DETAILS))
    /** The window after a dispatch message is said (T7.17). START too: a wake in it still starts a report. */
    val ACK = KeywordSet("ack", listOf(START, START_LEGACY, GOT_IT, COPY_THAT, ROGER_THAT, UNDERSTOOD))

    /** [REVIEW] while the phone's own voice plays: every threshold raised by [boost] (08 §4.4, §6.3 barge-in). */
    fun reviewPlayback(review: KeywordSet = REVIEW, boost: Float = ListenTuning().playbackThresholdBoost): KeywordSet =
        KeywordSet(REVIEW_PLAYBACK, review.keywords.map { it.copy(threshold = (it.threshold + boost).coerceIn(0f, 1f)) })

    const val REVIEW_PLAYBACK = "review_tts"

    /** The phrase sets (the playback variant is derived from [REVIEW]; [tuned] adds it). */
    val ALL: List<KeywordSet> = listOf(IDLE, RECORDING, CLOSING, REVIEW, ACK)

    /** Every distinct keyword across [ALL]. */
    val keywords: List<Keyword> get() = ALL.flatMap { it.keywords }.distinctBy { it.id }

    /** [ALL] with [tuning]'s overrides, plus the review set's playback variant at its boost. */
    fun tuned(tuning: ListenTuning = ListenTuning()): List<KeywordSet> {
        val sets = tuning.apply(ALL)
        return sets + reviewPlayback(sets.first { it.name == REVIEW.name }, tuning.playbackThresholdBoost)
    }
}
