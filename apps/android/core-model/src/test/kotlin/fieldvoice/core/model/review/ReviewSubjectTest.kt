package fieldvoice.core.model.review

import fieldvoice.core.model.session.FieldVoiceJson
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [ReviewSubject.from] over the shared contract fixtures (/schemas/fixtures/review-bundle). */
class ReviewSubjectTest {

    private fun item(name: String): ReviewItem {
        val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"), "fixtures/review-bundle")
        val b = FieldVoiceJson.decodeFromString(ReviewBundle.serializer(), File(dir, "$name.json").readText())
        return ReviewItem(b.reports.single(), b.transcript, b.answer)
    }

    @Test fun `the server's sentence is what is read back`() {
        val s = ReviewSubject.from(item("hazard-pin"))
        assertEquals("Tree on lines, about 10 feet from you by the pond, high severity. Confirm?", s.summary)
        assertEquals(ReviewPolicy.Explicit(offerEscalation = true), s.policy)
        assertEquals(listOf("hazard", "location"), s.slots.map { it.key })
    }

    @Test fun `AskSlot reads back what the server heard`() {
        val s = ReviewSubject.from(item("ask-slot"))
        assertEquals("asset_id", s.slots.first().key)
        assertEquals("4471", s.slots.first().heard)
        assertEquals(s.slots.size, s.slots.map { it.key }.distinct().size)
    }

    @Test fun `AskSlot on a slot the report doesn't list still asks it`() {
        val base = item("hazard-pin")
        val r = base.report.copy(reviewPolicy = ReviewPolicy.AskSlot("pole_number", "4471"))
        val s = ReviewSubject.from(base.copy(report = r))
        assertEquals(SlotChoice("pole_number", "pole_number", "4471"), s.slots.first())
        assertEquals(listOf("pole_number", "hazard", "location"), s.slots.map { it.key })
    }

    @Test fun `only editable slots can be changed by voice`() {
        val base = item("hazard-pin")
        val r = base.report.copy(slots = base.report.slots.map { if (it.key == "hazard") it.copy(editable = false) else it })
        assertEquals(listOf("location"), ReviewSubject.from(base.copy(report = r)).slots.map { it.key })
    }

    @Test fun `a blank summary falls back to the slot template`() {
        val base = item("cloud")
        val r = base.report.copy(spokenSummary = " ", title = null)
        assertEquals("Equipment noise. Somewhere near you, not pinned down. Medium severity.", ReviewSubject.from(base.copy(report = r)).summary)
        val titled = base.report.copy(spokenSummary = "")
        assertEquals("Loud transformer hum. Somewhere near you, not pinned down. Medium severity.", ReviewSubject.from(base.copy(report = titled)).summary)
    }

    @Test fun `a blank answer summary falls back to the citation`() {
        val answered = item("answer")
        val a = ReviewSubject.from(answered.copy(report = answered.report.copy(spokenSummary = "")))
        assertEquals("Per Switching and Tagging Manual, rev 2026.2, section 4.3: Hold order tags are red, and the person holding the clearance signs them.", a.summary)
        val refused = item("answer-refused")
        val r = ReviewSubject.from(refused.copy(report = refused.report.copy(spokenSummary = "")))
        assertEquals("I couldn't find that in No company document covers this.", r.summary)
    }

    @Test fun `every fixture makes a subject the dialog can present`() {
        val dialog = ReviewDialog(ids = DialogFixtures.FixedIds())
        val dir = File(System.getProperty("fieldvoice.schemasDir")!!, "fixtures/review-bundle")
        dir.listFiles { f -> f.extension == "json" }!!.forEach { f ->
            val s = ReviewSubject.from(item(f.nameWithoutExtension))
            assertTrue(s.summary.isNotBlank(), f.name)
            val t = dialog.reduce(DialogState.Idle, DialogEvent.Present(DialogFixtures.T, s))
            assertTrue(t.effects.any { it is DialogEffect.Speak }, "${f.name}: nothing said")
        }
    }
}
