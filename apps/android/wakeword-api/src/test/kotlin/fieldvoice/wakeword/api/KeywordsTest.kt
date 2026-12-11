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
        assertEquals(setOf(KeywordRole.END, KeywordRole.CANCEL, KeywordRole.URGENT_HINT), roles["recording"])
        assertEquals(setOf(KeywordRole.CONTINUE, KeywordRole.START, KeywordRole.CANCEL), roles["closing"])
        assertTrue(roles.getValue("review").containsAll(setOf(KeywordRole.CONFIRM, KeywordRole.CHANGE, KeywordRole.REPEAT)))
        assertTrue(PilotKeywordSets.keywords.all { it.locale == "en-US" }, "ADR-0001: English only")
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
