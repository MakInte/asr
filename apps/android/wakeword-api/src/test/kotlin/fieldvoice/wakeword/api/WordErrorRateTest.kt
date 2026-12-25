package fieldvoice.wakeword.api

import kotlin.test.Test
import kotlin.test.assertEquals

class WordErrorRateTest {
    @Test fun `normalizing drops case and punctuation but keeps apostrophes inside words`() {
        assertEquals(listOf("that's", "correct", "the", "pole", "is", "down"), WordErrorRate.normalize("That’s correct. The pole -- is DOWN!"))
        assertEquals(listOf("route", "9"), WordErrorRate.normalize("'Route' 9"))
        assertEquals(emptyList(), WordErrorRate.normalize("  ...  "))
    }

    @Test fun `identical text has no errors`() {
        val c = WordErrorRate.counts("Crew six on site.", "crew six on site")
        assertEquals(WordErrorRate.Counts(0, 0, 0, 4), c)
        assertEquals(0.0, c.wer)
    }

    @Test fun `substitution, deletion and insertion are each counted once`() {
        assertEquals(WordErrorRate.Counts(1, 0, 0, 4), WordErrorRate.counts("crew six on site", "crew sex on site"))
        assertEquals(WordErrorRate.Counts(0, 1, 0, 4), WordErrorRate.counts("crew six on site", "crew on site"))
        assertEquals(WordErrorRate.Counts(0, 0, 1, 4), WordErrorRate.counts("crew six on site", "crew six on the site"))
        assertEquals(0.75, WordErrorRate.counts("a b c d", "a x").wer) // one substitution, two deletions
    }

    @Test fun `empty sides`() {
        assertEquals(WordErrorRate.Counts(0, 3, 0, 3), WordErrorRate.counts("one two three", ""))
        assertEquals(1.0, WordErrorRate.counts("", "noise").wer)
        assertEquals(0.0, WordErrorRate.counts("", "").wer)
    }

    @Test fun `counts add up across clips`() {
        val total = WordErrorRate.counts("a b", "a c") + WordErrorRate.counts("x y z", "x y z w")
        assertEquals(WordErrorRate.Counts(1, 0, 1, 5), total)
        assertEquals(0.4, total.wer)
    }
}
