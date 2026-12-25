package fieldvoice.wakeword.api

import fieldvoice.core.model.FramePos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KeywordsTest {
    @Test fun `pilot sets cover the 08 §4_4 roles and are English`() {
        val roles = PilotKeywordSets.ALL.associate { set -> set.name to set.keywords.map { it.role }.toSet() }
        assertEquals(setOf(KeywordRole.START), roles["idle"])
        assertEquals(setOf(KeywordRole.END, KeywordRole.CANCEL, KeywordRole.URGENT_HINT, KeywordRole.COMMAND), roles["recording"])
        assertTrue(PilotKeywordSets.ALL.filter { it.name != "recording" }.none { s -> s.keywords.any { it.role == KeywordRole.COMMAND } },
            "T8.5: commands only after the wake phrase")
        assertEquals(setOf(KeywordRole.CONTINUE, KeywordRole.START, KeywordRole.CANCEL), roles["closing"])
        assertTrue(roles.getValue("review").containsAll(setOf(KeywordRole.CONFIRM, KeywordRole.CHANGE, KeywordRole.REPEAT)))
        assertTrue(KeywordRole.START in roles.getValue("review"), "a wake ends the review dialog (08 §6.1)")
        assertEquals(setOf(KeywordRole.START, KeywordRole.ACK), roles["ack"], "T7.17: a wake still starts a report")
        assertTrue(PilotKeywordSets.keywords.all { it.locale == "en-US" }, "ADR-0001: English only")
        // T3.1: the ticket's roles each have a phrase; CHANGE covers the location slot.
        val all = PilotKeywordSets.keywords
        listOf(KeywordRole.START, KeywordRole.END, KeywordRole.CONFIRM, KeywordRole.CANCEL, KeywordRole.CONTINUE, KeywordRole.URGENT_HINT)
            .forEach { r -> assertTrue(all.any { it.role == r }, "no $r phrase") }
        assertTrue(all.any { it.role == KeywordRole.CHANGE && it.slot == "location" })
    }

    @Test fun `phrases live during idle and recording have two words or more`() {
        // T1.9's single words ("urgent", "later") fired on ordinary speech in the host replay. The closing (3 s)
        // and review (prompted dialog) sets are live only briefly, so "continue" and "confirm" stay; so does
        // "understood" in the 10 s after a dispatch message (T7.17).
        listOf(PilotKeywordSets.IDLE, PilotKeywordSets.RECORDING).flatMap { it.keywords }.forEach { k ->
            k.spoken.forEach { said -> assertTrue(said.trim().split(' ').size >= 2, "${k.id}: '$said' is a single word") }
        }
        assertTrue(PilotKeywordSets.CANCEL.threshold > PilotKeywordSets.START.threshold, "CANCEL discards: stricter (08 §4.4)")
    }

    @Test fun `the playback variant is the review set with every threshold raised`() {
        val tuned = PilotKeywordSets.tuned(ListenTuning(playbackThresholdBoost = 0.2f))
        val review = tuned.first { it.name == "review" }
        val playback = tuned.first { it.name == PilotKeywordSets.REVIEW_PLAYBACK }
        assertEquals(review.keywords.map { it.id }, playback.keywords.map { it.id })
        review.keywords.zip(playback.keywords).forEach { (a, b) -> assertEquals(minOf(1f, a.threshold + 0.2f), b.threshold, 1e-6f, a.id) }
        assertEquals(PilotKeywordSets.ALL.map { it.name } + PilotKeywordSets.REVIEW_PLAYBACK, tuned.map { it.name })
    }

    @Test fun `bad configs are rejected`() {
        assertFailsWith<IllegalArgumentException> { Keyword("Start hey", KeywordRole.START, "hey") }
        assertFailsWith<IllegalArgumentException> { Keyword("start.x", KeywordRole.START, " ") }
        assertFailsWith<IllegalArgumentException> { Keyword("start.x", KeywordRole.START, "x", threshold = 1.5f) }
        assertFailsWith<IllegalArgumentException> {
            KeywordSet("s", listOf(PilotKeywordSets.START, PilotKeywordSets.START.copy(phrase = "other")))
        }
        assertFailsWith<IllegalArgumentException> {
            Detection(PilotKeywordSets.START, null, "e", "m", 0, FramePos(10), FramePos(5))
        }
    }
}
