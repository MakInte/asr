package fieldvoice.core.model.review

import fieldvoice.core.model.session.FieldVoiceJson
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals

/** [ReportDetails]: the wider fields (T7.27) as the review screen reads them. */
class ReportDetailsTest {

    private fun report(name: String): Report {
        val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"), "fixtures/review-bundle")
        return FieldVoiceJson.decodeFromString(ReviewBundle.serializer(), File(dir, "$name.json").readText()).reports.single()
    }

    private fun fields(json: String) = FieldVoiceJson.decodeFromString(JsonObject.serializer(), json)

    @Test fun `the shared fixture's wider fields read typed`() {
        val d = report("hazard-wide").details
        assertEquals("Tree on line at P-4410 on County Road 9, road blocked", d.headline)
        assertEquals("blocked", d.roadAccess)
        assertEquals("tree", d.crewTypeNeeded)
        assertEquals(listOf("bucket truck", "chipper"), d.equipment)
        assertEquals("There's a dog in the yard.", d.notesForOthers)
        assertEquals(listOf("County Road 9"), d.locationPhrases)
        assertEquals(listOf(PhotoRef(2, "the wire under the oak")), d.photoRefs)
    }

    @Test fun `a report from an older server has none of them`() {
        assertEquals(ReportDetails(), report("hazard-pin").details)
    }

    @Test fun `unknown, blank, null and ill-typed values read as absent`() {
        val d = ReportDetails.of(fields("""
            {"dispatcher_headline": "  ", "road_access": "unknown", "crew_type_needed": null, "notes_for_others": 7,
             "equipment_needed": ["chipper", 3, " ", null], "location_phrases": "Maple",
             "photo_refs": [{"photo": 2}, {"photo": "3"}, {"photo": 0, "about": "x"}, {"photo": 2, "about": "again"}, 4]}
        """))
        assertEquals(ReportDetails(equipment = listOf("chipper"), photoRefs = listOf(PhotoRef(2, ""))), d)
    }
}
