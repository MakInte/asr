package fieldvoice.capture.sdk.feedback

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenTextTest {
    private fun say(line: String) = SpokenText.join(SpokenText.forLexicon(line))

    @Test fun `a line ID is read digit by digit and split from its letter`() {
        assertEquals("Fault ahead on line P one zero zero seven.", say("Fault ahead on line P-1007."))
        assertEquals("pole forty two B", say("pole 42/B #"))
    }

    @Test fun `short numbers are read as numbers`() {
        assertEquals("line twelve, then nine, then twenty, then ninety nine, then zero", say("line 12, then 9, then 20, then 99, then 0"))
    }

    @Test fun `acronyms are spelled, ordinary capitals are not`() {
        assertEquals("Report your E T R. OK, I will.", say("Report your ETR. OK, I will."))
        assertEquals("Paused", say("Paused"))
        assertEquals("ABCDE", say("ABCDE")) // too long to be an acronym we spell
    }

    @Test fun `the product name is said the way it sounds`() {
        assertEquals("okay are scribe", say("okay Rscribe"))
    }

    @Test fun `apostrophes stay inside the word`() {
        assertEquals("It's saved, don't worry.", say("It's saved, don’t worry."))
    }

    @Test fun `each span remembers where it started in the line`() {
        val spans = SpokenText.forLexicon("Line P-1007 down")
        assertEquals(listOf(0, 5, 7, 12), spans.map { it.sourceOffset })
        assertEquals("one zero zero seven", spans[2].text)
    }

    @Test fun `sentences split at full stops and question marks, empty ones dropped`() {
        val s = SpokenText.sentences("Report saved. Say continue to add to it?  . Line 12 clear")
        assertEquals(listOf("Report saved.", "Say continue to add to it?", "Line twelve clear"), s.map(SpokenText::join))
        assertEquals(14, s[1].first().sourceOffset)
    }
}
