package fieldvoice.core.model.review

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TranscriptTokensTest {
    @Test fun `sparse timed words land on the tokens they spell, the rest are interpolated in order`() {
        // screen-only.json: four timed words in a fifteen-word segment, one repeated ("the").
        val seg = Segment(
            0, 900, 8300, "meter at the uh the back of the the seal's broken and the glass is",
            listOf(Word("meter", 900, 1300, 0.71), Word("seal's", 4200, 4700, 0.38), Word("broken", 4700, 5200, 0.44), Word("glass", 6400, 6900, 0.29)),
        )
        val t = TranscriptTokens.of(seg)
        assertEquals(15, t.size)
        assertEquals(listOf(0, 9, 10, 13), t.filter { it.timed }.map { it.index })
        assertEquals(0.38, t[9].conf)
        assertNull(t[1].conf)
        assertEquals(4200, t[9].startMs)
        assertTrue(t.zipWithNext().all { (a, b) -> a.startMs <= b.startMs }, "times never go back: ${t.map { it.startMs }}")
        assertTrue(t[1].startMs >= 1300 && t[8].startMs < 4200, "the gap is spread between its timed neighbours")
        assertEquals(8300, t.last().endMs)
    }

    @Test fun `no timed words spreads the segment over its words, and a word with no match is skipped`() {
        val t = TranscriptTokens.of(Segment(0, 1000, 2000, "aa bb", listOf(Word("zz", 1500))))
        assertEquals(listOf(1000L, 1500L), t.map { it.startMs })
        assertTrue(t.none { it.timed })
    }

    @Test fun `punctuation and case don't stop a match`() {
        val t = TranscriptTokens.of(Segment(0, 0, 3000, "Urgent, wire down.", listOf(Word("urgent", 100, 400, 0.9), Word("down", 900))))
        assertEquals(listOf(true, false, true), t.map { it.timed })
    }
}
