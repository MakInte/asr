package fieldvoice.core.assessment

import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The catalogue a fresh org gets (setup.with_defaults), plus two materials. */
internal val CATALOGUE: Catalogue = FieldVoiceJson.decodeFromString(
    Catalogue.serializer(),
    """
    {"lists": {
      "hazard_type": [
        {"code": "wire_down", "name": "Wire down", "sort": 0, "attrs": {"spoken": "wire down, wires down, line down, downed wire", "severity": "critical", "safety": "yes", "default": true}},
        {"code": "pole_down", "name": "Pole down", "sort": 3, "attrs": {"spoken": "pole down, pole is down, broken pole", "severity": "high", "safety": "yes"}},
        {"code": "tree_on_line", "name": "Tree on line", "sort": 4, "attrs": {"spoken": "tree on the line, tree on line", "severity": "high", "safety": "no"}},
        {"code": "leaning_pole", "name": "Leaning pole", "sort": 5, "attrs": {"spoken": "leaning pole, pole leaning", "severity": "medium", "safety": "no"}}
      ],
      "damage_code": [
        {"code": "broken_pole", "name": "Broken pole", "sort": 0, "attrs": {"default": true}},
        {"code": "crossarm", "name": "Crossarm", "sort": 2, "attrs": {}},
        {"code": "vegetation", "name": "Tree or vegetation", "sort": 4, "attrs": {}}
      ],
      "circuit": [], "asset_id_format": []},
     "materials": [
       {"code": "XARM8", "name": "Crossarm", "unit": "each", "category": "hardware"},
       {"code": "insulator", "name": "Insulator", "unit": "each", "category": null}
     ],
     "templates": [
       {"code": "damage_checklist", "version": 1, "kind": "checklist", "name": "Damage", "body": {"items": [{"id": "a", "text": "A", "kind": "check"}]}},
       {"code": "damage_checklist", "version": 2, "kind": "checklist", "name": "Damage", "body": {"items": [
         {"id": "isolated", "text": "Is the area isolated?", "kind": "yes_no"},
         {"id": "spans", "text": "Spans down", "kind": "number", "unit": "spans", "min": 0, "max": 20},
         {"id": "access", "text": "Access", "kind": "choice", "choices": ["Road", "Off road", "Walk in"]},
         {"id": "photo", "text": "Photo of the pole top", "kind": "photo"},
         {"id": "note", "text": "Anything else", "kind": "text", "required": false}
       ]}},
       {"code": "pole_damage", "version": 1, "kind": "checklist", "name": "Pole", "body": {"items": [{"id": "x", "text": "X", "kind": "check"}]}},
       {"code": "morning", "version": 1, "kind": "briefing", "name": "Morning", "body": {"items": [{"id": "x", "text": "X", "kind": "check"}]}}
     ],
     "etag": "\"e1\""}
    """.trimIndent(),
)

class QuickAssessmentTest {
    @Test fun `the catalogue gives hazards with their severity and safety, and conditions with their phrases`() {
        val wire = CATALOGUE.hazards.first()
        assertEquals(Severity.CRITICAL, wire.severity)
        assertTrue(wire.safety)
        assertEquals(false, CATALOGUE.hazards.first { it.code == "tree_on_line" }.safety)
        val veg = CATALOGUE.conditions.first { it.code == "vegetation" }
        assertTrue("tree" in veg.phrases && "vegetation" in veg.phrases && "tree or vegetation" in veg.phrases)
    }

    @Test fun `one sentence sets the condition, the hazard, the materials and their quantity`() {
        val a = QuickAssessment.parse("Broken pole on Elm, wires down, need two crossarms and an insulator.", CATALOGUE)
        assertEquals("broken_pole", a.condition?.code)
        assertEquals("wire_down", a.hazard?.code)                  // the most severe of wire down and broken pole
        assertEquals(listOf("XARM8" to 2.0, "insulator" to 1.0), a.materials.map { it.code to it.quantity })
        val b = QuickAssessment.parse("3 insulators and a couple of crossarms", CATALOGUE)
        assertEquals(mapOf("XARM8" to 2.0, "insulator" to 3.0), b.materials.associate { it.code to it.quantity })
    }

    @Test fun `severity is read only when said as one`() {
        assertEquals(Severity.HIGH, QuickAssessment.spokenSeverity("high priority please"))
        assertEquals(Severity.LOW, QuickAssessment.spokenSeverity("severity is low"))
        assertEquals(Severity.CRITICAL, QuickAssessment.spokenSeverity("this is critical"))
        assertNull(QuickAssessment.spokenSeverity("high voltage line"))
    }

    @Test fun `a safety hazard sets the flag and raises severity to at least high, never lowering it`() {
        val pole = CATALOGUE.hazards.first { it.code == "pole_down" }
        val changes = QuickAssessment.changes(Assessment(hazard = pole), Severity.LOW, emptyMap())
        assertEquals(
            listOf(
                FieldChange(QuickAssessment.PATH_HAZARD, JsonPrimitive("pole_down")),
                FieldChange(QuickAssessment.PATH_SAFETY, JsonPrimitive(true)),
                FieldChange(Revision.SEVERITY, JsonPrimitive("high")),
            ),
            changes,
        )
        val leaning = CATALOGUE.hazards.first { it.code == "leaning_pole" }
        assertEquals(Severity.CRITICAL, QuickAssessment.severity(Assessment(hazard = leaning, severity = Severity.LOW), Severity.CRITICAL))
        assertTrue(QuickAssessment.changes(Assessment(severity = Severity.LOW), Severity.HIGH, emptyMap()).isEmpty())
    }

    @Test fun `nothing changes for what the report already says, and materials merge by code`() {
        val fields: Map<String, JsonElement> = mapOf(
            "damage_code" to JsonPrimitive("broken_pole"),
            "materials" to JsonArray(listOf(JsonObject(mapOf("code" to JsonPrimitive("insulator"), "name" to JsonPrimitive("Insulator"),
                "unit" to JsonPrimitive("each"), "quantity" to JsonPrimitive(1))))),
        )
        val broken = CATALOGUE.conditions.first { it.code == "broken_pole" }
        val a = Assessment(condition = broken, materials = QuickAssessment.parse("two crossarms", CATALOGUE).materials)
        val changes = QuickAssessment.changes(a, Severity.MEDIUM, fields)
        assertEquals(listOf(QuickAssessment.PATH_MATERIALS), changes.map { it.path })
        val merged = changes.single().value as JsonArray
        assertEquals(listOf("insulator", "XARM8"), merged.map { (it as JsonObject)["code"]!!.jsonPrimitive.content })
        assertEquals(listOf(1.0, 2.0), QuickAssessment.materialsOf(mapOf("materials" to merged)).map { it.quantity })
        assertEquals("2", QuickAssessment.quantityText(2.0))
        assertEquals("2.5", QuickAssessment.quantityText(2.5))
    }

    @Test fun `a material's quantity is set, and zero takes it off`() {
        val one = MaterialCount("insulator", "Insulator", "each", 1.0)
        val added = QuickAssessment.setQuantity(emptyMap(), one)!!
        val fields = mapOf("materials" to added.value)
        assertNull(QuickAssessment.setQuantity(fields, one))
        assertEquals(listOf(3.0), QuickAssessment.materialsOf(mapOf("materials" to QuickAssessment.setQuantity(fields, one.copy(quantity = 3.0))!!.value)).map { it.quantity })
        assertEquals(JsonArray(emptyList()), QuickAssessment.setQuantity(fields, one.copy(quantity = 0.0))!!.value)
        assertNull(QuickAssessment.setQuantity(emptyMap(), one.copy(quantity = 0.0)))
    }

    @Test fun `an empty catalogue or sentence reads nothing`() {
        assertTrue(QuickAssessment.parse("wire down", Catalogue()).empty)
        assertTrue(QuickAssessment.parse("  ", CATALOGUE).empty)
    }
}

class ChecklistsTest {
    private val damage = Checklists.forType("utility.hazard@1.0.0", CATALOGUE)!!

    @Test fun `a report type finds its own checklist, else the newest damage checklist, never a briefing`() {
        assertEquals("pole_damage", Checklists.forType("utility.pole_damage@1.0.0", CATALOGUE)?.code)
        assertEquals("damage_checklist" to 2, damage.code to damage.version)
        assertNull(Checklists.forType("utility.morning@1", Catalogue(templates = CATALOGUE.templates.filter { it.kind == "briefing" })))
    }

    @Test fun `answers are checked against the item and required ones listed until given`() {
        val ids = { m: Map<String, JsonElement> -> Checklists.missing(damage, m).map { it.id } }
        assertEquals(listOf("isolated", "spans", "access"), ids(emptyMap()))
        val answers = mapOf("isolated" to JsonPrimitive(false), "spans" to JsonPrimitive(21), "access" to JsonPrimitive("Road"))
        assertEquals(listOf("spans"), ids(answers))
        assertEquals(emptyList(), ids(answers + ("spans" to JsonPrimitive(2))))
        assertEquals(false, Checklists.valid(damage.body.items[2], JsonPrimitive("Boat")))
    }

    @Test fun `answers are stored with the template and version, and read back only for that template`() {
        val answers = mapOf("isolated" to JsonPrimitive(true), "access" to JsonPrimitive("Walk in"), "spans" to JsonPrimitive("two"))
        val stored = Checklists.encode(damage, answers)
        assertEquals("""{"template":"damage_checklist","version":2,"answers":{"isolated":true,"access":"Walk in"}}""", stored.toString())
        val fields = mapOf("checklist" to stored)
        assertEquals(setOf("isolated", "access"), Checklists.answersOf(fields, damage).keys)
        assertEquals(2, Checklists.versionOf(fields))
        assertTrue(Checklists.answersOf(fields, Checklists.forType("utility.pole_damage@1", CATALOGUE)!!).isEmpty())
    }

    @Test fun `a spoken answer fills an item`() {
        val (isolated, spans, access) = damage.body.items
        assertEquals(JsonPrimitive(true), Checklists.fromSpeech(isolated, "Yes it is"))
        assertEquals(JsonPrimitive(false), Checklists.fromSpeech(isolated, "no"))
        assertEquals(JsonPrimitive(3.0), Checklists.fromSpeech(spans, "3 spans"))
        assertNull(Checklists.fromSpeech(spans, "40"))
        assertEquals(JsonPrimitive("Off road"), Checklists.fromSpeech(access, "it's off road"))
    }
}
