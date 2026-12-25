package fieldvoice.wakeword.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ListenTuningTest {
    @Test fun `overrides from JSON apply by keyword id and keep the rest`() {
        val t = ListenTuning.fromJson(
            """{"keywords": {"start.okay_field_voice": {"threshold": 0.4}, "continue.continue": {"boost": 3.0}},
               "vad": {"threshold": 0.6, "min_silence_ms": 500}, "gate": {"hangover_ms": 800, "enabled": false}}""",
        )
        val all = PilotKeywordSets.tuned(t)
        // The playback variant adds the boost on top (KeywordsTest); the phrase sets carry the overrides as given.
        val sets = all.filter { it.name != PilotKeywordSets.REVIEW_PLAYBACK }
        assertEquals(0.5f, all.last().keywords.first { it.id == "start.okay_field_voice" }.threshold, 1e-6f)
        val byId = sets.flatMap { it.keywords }.associateBy { it.id }
        assertEquals(0.4f, byId.getValue("start.okay_field_voice").threshold)
        assertEquals(PilotKeywordSets.START.boost, byId.getValue("start.okay_field_voice").boost)
        assertEquals(3.0f, byId.getValue("continue.continue").boost)
        assertEquals(PilotKeywordSets.CONTINUE.threshold, byId.getValue("continue.continue").threshold)
        assertEquals(PilotKeywordSets.CANCEL, byId.getValue("cancel.cancel_recording"))
        // START is in idle, closing and review: every copy changes.
        assertTrue(sets.filter { s -> s.keywords.any { it.id == "start.okay_field_voice" } }
            .all { s -> s.keywords.first { it.id == "start.okay_field_voice" }.threshold == 0.4f })
        assertEquals(VadConfig(threshold = 0.6f, minSilenceMs = 500), t.vad)
        assertEquals(GateConfig(enabled = false, hangoverMs = 800), t.gate)
        assertEquals(t, ListenTuning.fromJson(t.toJson()))
        assertEquals("{}", ListenTuning().toJson())
    }

    @Test fun `bad tuning is refused instead of silently ignored`() {
        assertFailsWith<IllegalArgumentException> { ListenTuning(keywords = mapOf("start.typo" to KeywordTuning(0.3f))).apply(PilotKeywordSets.ALL) }
        assertFailsWith<IllegalArgumentException> { ListenTuning.fromJson("""{"keywords": {"start.okay_field_voice": {"threshold": 1.5}}}""") }
        assertFailsWith<IllegalArgumentException> { ListenTuning.fromJson("""{"vad": {"threshold": 0.5, "neg_threshold": 0.7}}""") }
        assertFailsWith<IllegalArgumentException> { ListenTuning.fromJson("""{"gate": {"hangoverMs": 5}}""") } // unknown key
    }
}
