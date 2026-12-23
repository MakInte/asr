package fieldvoice.core.model.review

import fieldvoice.core.model.review.TranscriptCheck.WordKey
import fieldvoice.core.model.session.FieldVoiceJson
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TranscriptCheckTest {
    private val transcript = Transcript(
        "tr_1", TranscriptKind.FINAL, "parakeet",
        listOf(
            Segment(0, 0, 3000, "leaning pole at one two three main", listOf(Word("pole", 400, 700, 0.95), Word("main", 2500, 2900, 0.41))),
            Segment(1, 3000, 6000, "cross arms cracked", listOf(Word("cross", 3100, 3400, 0.52), Word("arms", 3400, 3700, 0.58))),
            Segment(2, 6000, 6100, ""),
        ),
    )
    private val check = TranscriptCheck(transcript, lowConfidence = 0.6)

    @Test fun `words are the server's, low confidence ones are flagged`() {
        assertEquals(listOf(7, 3, 0), check.words.map { it.size })
        assertEquals(listOf("main", "cross", "arms"), check.words.flatten().filter { it.low }.map { it.heard })
        assertEquals(3, check.lowCount)
        assertEquals("leaning pole at one two three main cross arms cracked", check.text)
        assertTrue(check.edits.isEmpty())
    }

    @Test fun `edits become one-word replacements in order, and the text follows them`() {
        val c = check
            .replace(WordKey(1, 1), "")
            .replace(WordKey(1, 0), " crossarms ")
            .replace(WordKey(0, 6), "Main Street")
        assertEquals(
            listOf(WordEdit(0, 6, 7, "Main Street"), WordEdit(1, 0, 1, "crossarms"), WordEdit(1, 1, 2, "")),
            c.edits,
        )
        assertEquals("leaning pole at one two three Main Street crossarms cracked", c.text)
        assertEquals(0, c.lowCount, "edited words no longer count as unchecked")
        assertTrue(c.words[1][1].edited)
        assertEquals("", c.words[1][1].text)
    }

    @Test fun `setting a word back to what was heard drops its edit, and an unknown word changes nothing`() {
        val c = check.replace(WordKey(0, 0), "learning").replace(WordKey(0, 0), "leaning")
        assertTrue(c.edits.isEmpty())
        assertSame(check, check.replace(WordKey(0, 99), "x"))
        assertTrue(check.replace(WordKey(0, 0), "x").reset().edits.isEmpty())
    }

    @Test fun `a segment whose words are all deleted leaves no double space`() {
        val c = (0 until 3).fold(check) { acc, i -> acc.replace(WordKey(1, i), "") }
        assertEquals("leaning pole at one two three main", c.text)
    }

    @Test fun `the wire shapes are snake case and always carry both lists`() {
        val body = FieldVoiceJson.encodeToString(SubmitRequest.serializer(), check.request(emptyList()))
        assertEquals("""{"verified_text":"leaning pole at one two three main cross arms cracked","word_edits":[],"photo_ids":[]}""", body)
        val view = FieldVoiceJson.decodeFromString(
            SessionTranscript.serializer(),
            """{"session_id":"01J","state":"processing","stage":"verify","transcript":{"id":"t","kind":"final","engine":"e",
               "segments":[{"idx":0,"start_ms":0,"end_ms":1,"text":"hi"}]},"verified":null,
               "verification":{"status":"awaiting","due_at":"2026-12-23T10:00:00Z","mode":null,"submitted_at":null,"photo_ids":[]},
               "low_confidence":0.6}""",
        )
        assertEquals(VerifyStatus.AWAITING, view.verification.status)
        assertTrue(view.verification.status.open)
        assertFalse(VerifyStatus.TIMED_OUT.open)
        assertEquals("hi", TranscriptCheck.of(view).text)
    }
}
