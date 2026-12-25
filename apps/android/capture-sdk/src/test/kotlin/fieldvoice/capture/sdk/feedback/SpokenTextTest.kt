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

    @Test fun `distances and times are read as quantities`() {
        assertEquals("Crew alert: road blocked, about one point four miles to the north", say("Crew alert: road blocked, about 1.4 miles to the north"))
        assertEquals("Downed wire, about five hundred fifty feet away", say("Downed wire, about 550 feet away"))
        // A number with no unit after it is an ID.
        assertEquals("one thousand two hundred meters, then pole one zero zero zero", say("1,200 meters, then pole 1000"))
        assertEquals("E T R in fifteen minutes for Wire down, unguarded", say("ETR in 15 minutes for Wire down, unguarded"))
        assertEquals("one hundred five customers", say("105 customers"))
    }

    @Test fun `a long sentence is cut at a comma, a short one isn't`() {
        val s = SpokenText.sentences("Fence cut and gate open at a substation by the lake, high severity. Downed wire, about 500 feet ahead")
        assertEquals(
            listOf("Fence cut and gate open at a substation by the lake,", "high severity.", "Downed wire, about five hundred feet ahead"),
            s.map(SpokenText::join),
        )
    }

    @Test fun `a decimal point is not the end of a sentence`() {
        assertEquals(1, SpokenText.sentences("About 1.4 miles ahead.").size)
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
