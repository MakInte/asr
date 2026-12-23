package fieldvoice.ui.review

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.core.assessment.Checklists
import fieldvoice.core.assessment.MaterialCount
import fieldvoice.core.assessment.QuickAssessment
import fieldvoice.core.model.review.Severity
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The ten-second assessment (T8.2) part-filled, and the pole-damage checklist dialog, light and dark. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h1100dp")
class AssessmentScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val fields = mapOf(
        "damage_code" to JsonPrimitive("broken_pole"),
        "hazard" to JsonPrimitive("pole_down"),
        "materials" to QuickAssessment.mergeMaterials(null, listOf(MaterialCount("XARM8", "Crossarm", "each", 2.0), MaterialCount("WIRE2", "Conductor #2", "ft", 150.0))),
        "checklist" to Checklists.encode(AssessmentFixtures.POLE_CHECKLIST, mapOf("isolated" to JsonPrimitive(true))),
    )

    private fun section(dark: Boolean, name: String) {
        compose.setContent {
            FieldVoiceTheme(if (dark) FieldVoiceContrast.DARK else FieldVoiceContrast.LIGHT) {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.foundation.layout.Box(Modifier.padding(16.dp)) {
                        AssessmentSection(AssessmentFixtures.CATALOGUE, "utility.pole_damage@1.0.0", fields, Severity.HIGH, {}, {}, {})
                    }
                }
            }
        }
        compose.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }

    @Test fun `the assessment, light`() = section(dark = false, "review_assessment_light")

    @Test fun `the assessment, dark`() = section(dark = true, "review_assessment_dark")
}

/** The checklist dialog: default screen size, as a dialog with a text field never idles on a tall one. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ChecklistScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `the checklist dialog, part answered`() {
        compose.setContent {
            FieldVoiceTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    ChecklistDialog(
                        AssessmentFixtures.POLE_CHECKLIST,
                        mapOf("isolated" to JsonPrimitive(true), "spans" to JsonPrimitive(2.0)),
                        onDismiss = {}, onSave = {},
                    )
                }
            }
        }
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(500)
        compose.onNode(isDialog()).captureRoboImage("src/test/screenshots/review_checklist.png")
    }
}
