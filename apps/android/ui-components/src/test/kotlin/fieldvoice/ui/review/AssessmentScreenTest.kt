package fieldvoice.ui.review

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import fieldvoice.capture.sdk.review.ReviewView
import fieldvoice.core.assessment.Catalogue
import fieldvoice.core.assessment.CatalogueItem
import fieldvoice.core.assessment.CatalogueMaterial
import fieldvoice.core.assessment.Checklists
import fieldvoice.core.assessment.QuickAssessment
import fieldvoice.core.assessment.Template
import fieldvoice.core.assessment.TemplateBody
import fieldvoice.core.assessment.TemplateItem
import fieldvoice.core.model.review.Revision
import fieldvoice.ui.map.LocalDrawBasemapTiles
import fieldvoice.ui.map.LocalMapStyleUrl
import fieldvoice.ui.theme.FieldVoiceTheme
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A catalogue like a fresh org's (setup.with_defaults), with materials and a pole-damage checklist. */
internal object AssessmentFixtures {
    private fun item(code: String, name: String, sort: Int, vararg attrs: Pair<String, String>) =
        CatalogueItem(code, name, JsonObject(attrs.associate { it.first to JsonPrimitive(it.second) }), sort)

    val POLE_CHECKLIST = Template(
        "pole_damage", 3, Template.CHECKLIST, "Pole damage checklist",
        TemplateBody(
            intro = "Answer what you can see from a safe distance.",
            items = listOf(
                TemplateItem("isolated", "Is the area made safe?", TemplateItem.YES_NO),
                TemplateItem("spans", "Spans down", TemplateItem.NUMBER, unit = "spans", min = 0.0, max = 20.0),
                TemplateItem("access", "Truck access", TemplateItem.CHOICE, choices = listOf("Road", "Off road", "Walk in")),
                TemplateItem("top", "Photo of the pole top", TemplateItem.PHOTO),
                TemplateItem("note", "Anything else", TemplateItem.TEXT, required = false),
            ),
        ),
    )

    val CATALOGUE = Catalogue(
        lists = mapOf(
            Catalogue.HAZARD_TYPE to listOf(
                item("wire_down", "Wire down", 0, "spoken" to "wire down, wires down, downed wire", "severity" to "critical", "safety" to "yes"),
                item("pole_down", "Pole down", 1, "spoken" to "pole down, broken pole", "severity" to "high", "safety" to "yes"),
                item("tree_on_line", "Tree on line", 2, "spoken" to "tree on the line", "severity" to "high", "safety" to "no"),
                item("leaning_pole", "Leaning pole", 3, "spoken" to "leaning pole", "severity" to "medium", "safety" to "no"),
            ),
            Catalogue.DAMAGE_CODE to listOf(
                item("broken_pole", "Broken pole", 0), item("downed_wire", "Downed wire", 1), item("crossarm", "Crossarm", 2),
                item("transformer", "Transformer", 3), item("vegetation", "Tree or vegetation", 4),
            ),
        ),
        materials = listOf(
            CatalogueMaterial("XARM8", "Crossarm", "each"), CatalogueMaterial("POLE40", "Pole 40 ft", "each"),
            CatalogueMaterial("INS", "Insulator", "each"), CatalogueMaterial("WIRE2", "Conductor #2", "ft"),
            CatalogueMaterial("CUT", "Cutout", "each"), CatalogueMaterial("ARR", "Arrester", "each"),
            CatalogueMaterial("GUY", "Guy wire", "ft"),
        ),
        templates = listOf(POLE_CHECKLIST),
        etag = "\"t\"",
    )
}

/** T8.2: the ten-second assessment and the checklist make the right field edits, in three taps or one sentence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AssessmentScreenTest {
    @get:Rule val compose = createComposeRule()

    private val revisions = mutableListOf<Revision>()

    private fun show(v: ReviewView, catalogue: Catalogue? = AssessmentFixtures.CATALOGUE, fixture: String = "corridor") = compose.setContent {
        CompositionLocalProvider(LocalMapStyleUrl provides null, LocalDrawBasemapTiles provides false, LocalCatalogue provides catalogue) {
            FieldVoiceTheme {
                ReviewScreen(v, ReviewFixtures.PLAYBACK, ReviewFixtures.track(fixture), ReviewFixtures::newId, { revisions += it }, {}, {})
            }
        }
    }

    private fun tap(tag: String) {
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun edits() = revisions.map { assertIs<Revision.FieldEdit>(it) }.map { it.path to it.value }

    @Test fun `three taps set the condition, a safety hazard with its severity, and a material`() {
        val v = ReviewFixtures.view("corridor")
        show(v)
        tap(AssessmentTags.condition("broken_pole"))
        tap(AssessmentTags.hazard("pole_down"))
        tap(AssessmentTags.material("XARM8"))
        assertEquals(
            listOf(
                "/fields/damage_code" to JsonPrimitive("broken_pole"),
                "/fields/hazard" to JsonPrimitive("pole_down"),
                "/fields/safety_hazard" to JsonPrimitive(true),
                Revision.SEVERITY to JsonPrimitive("high"),
                "/fields/materials" to JsonArray(listOf(buildJsonObject {
                    put("code", "XARM8"); put("name", "Crossarm"); put("unit", "each"); put("quantity", 1.0)
                })),
            ),
            edits(),
        )
        revisions.forEach { assertEquals(v.version, it.baseVersion) }
    }

    @Test fun `six materials show first and the rest behind More`() {
        show(ReviewFixtures.view("corridor"))
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasTestTag(AssessmentTags.MORE_MATERIALS))
        compose.onNodeWithTag(AssessmentTags.material("GUY")).assertDoesNotExist()
        tap(AssessmentTags.MORE_MATERIALS)
        tap(AssessmentTags.material("GUY"))
        assertEquals("/fields/materials", edits().single().first)
    }

    @Test fun `without a catalogue on the phone, or for an answer, there is no assessment`() {
        show(ReviewFixtures.view("corridor"), catalogue = null)
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasTestTag(ReviewTags.LOCATION))
        compose.onNodeWithTag(AssessmentTags.SECTION).assertDoesNotExist()
    }

    @Test fun `one sentence makes the same edits`() {
        show(ReviewFixtures.view("corridor"))
        tap(AssessmentTags.SAY)
        compose.onNodeWithTag(AssessmentTags.SAY_SAVE).assertIsNotEnabled()
        compose.onNodeWithTag(AssessmentTags.SAY_FIELD).performTextReplacement("Broken pole, wires down, need two crossarms")
        compose.onNodeWithText("Understood: Broken pole · Wire down · 2 × Crossarm").assertExists()
        compose.onNodeWithTag(AssessmentTags.SAY_SAVE).performClick()
        assertEquals(
            listOf("/fields/damage_code", "/fields/hazard", "/fields/safety_hazard", "/fields/materials", Revision.SEVERITY),
            edits().map { it.first },
        )
        assertEquals(JsonPrimitive("critical"), edits().last().second)
    }

    @Test fun `the report type's checklist is answered on screen and stored with its version`() {
        show(ReviewFixtures.view("corridor"))
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasTestTag(AssessmentTags.CHECKLIST))
        compose.onNodeWithText("0 of 4 answered").assertExists()
        tap(AssessmentTags.CHECKLIST)
        compose.onNodeWithText("Answer what you can see from a safe distance.").assertExists()
        compose.onNodeWithText("Take this photo with the camera").assertExists()
        compose.onNodeWithText("Required still open: 3").assertExists()
        compose.onNodeWithTag(AssessmentTags.answer("isolated", "yes")).performClick()
        repeat(3) { compose.onNodeWithTag(AssessmentTags.answer("spans", "more")).performScrollTo().performClick() }   // 0, 1, 2
        compose.onNodeWithTag(AssessmentTags.answer("access", "1")).performScrollTo().performClick()
        compose.onNodeWithTag(AssessmentTags.CHECKLIST_LEFT).assertDoesNotExist()
        compose.onNodeWithTag(AssessmentTags.CHECKLIST_SAVE).performClick()
        val (path, value) = edits().single()
        assertEquals(Checklists.PATH, path)
        assertEquals("""{"template":"pole_damage","version":3,"answers":{"isolated":true,"spans":2.0,"access":"Off road"}}""", value.toString())
    }

    @Test fun `a report's own answers and materials show, and the stepper changes a quantity`() {
        val v = ReviewFixtures.view("corridor")
        val r = v.item.report
        val fields = JsonObject(
            r.fields + mapOf(
                "materials" to QuickAssessment.mergeMaterials(null, listOf(fieldvoice.core.assessment.MaterialCount("XARM8", "Crossarm", "each", 2.0))),
                "checklist" to Checklists.encode(AssessmentFixtures.POLE_CHECKLIST, mapOf("isolated" to JsonPrimitive(false))),
            ),
        )
        show(v.copy(item = v.item.copy(report = r.copy(fields = fields))))
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasTestTag(AssessmentTags.CHECKLIST))
        compose.onNodeWithText("1 of 4 answered").assertExists()
        compose.onNodeWithTag(AssessmentTags.material("XARM8")).assertDoesNotExist()
        tap(AssessmentTags.fewer("XARM8"))
        val (_, value) = edits().single()
        assertEquals(listOf(1.0), QuickAssessment.materialsOf(mapOf("materials" to value)).map { it.quantity })
    }
}
