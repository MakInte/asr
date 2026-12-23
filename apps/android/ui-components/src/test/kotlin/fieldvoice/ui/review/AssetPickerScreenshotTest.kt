package fieldvoice.ui.review

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.ui.map.LatLon
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The asset picker (Rscribe T8.1): the nearby list, and the list narrowed by a dictated number while offline. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// The default screen size: as in ReviewScreenTest, a dialog's text field on a tall one never lets Compose idle.
@Config(sdk = [35])
class AssetPickerScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private fun show(fresh: Boolean) = compose.setContent {
        FieldVoiceTheme {
            Surface(color = MaterialTheme.colorScheme.background) {
                AssetPickerDialog(
                    "Pole", "P-4410", LatLon(41.8778, -87.6305), "pole",
                    { _, _, _ ->
                        AssetChoices(
                            listOf(
                                AssetChoice("P-4410", "pole", null, 12.0),
                                AssetChoice("P-4417", "pole", "Elm St riser", 85.0),
                                AssetChoice("P-4418", "pole", null, 160.0),
                                AssetChoice("TX-404", "transformer", null, 420.0),
                            ),
                            listOf("City of Example GIS"), fresh,
                        )
                    },
                    evidence = 1400, onPlayback = {}, onDismiss = {}, onSave = {},
                )
            }
        }
    }

    /** The text field's cursor blinks forever: step the clock instead of waiting for idle. */
    private fun settle() {
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(500)
    }

    @Test fun `nearby assets, the current one ticked`() {
        show(fresh = true)
        settle()
        compose.onNode(isDialog()).captureRoboImage("src/test/screenshots/review_asset_picker.png")
    }

    @Test fun `a dictated number narrows the list, offline`() {
        show(fresh = false)
        settle()
        compose.onNodeWithTag(AssetPickerTags.FIELD).performTextReplacement("pole four four one")
        compose.mainClock.advanceTimeBy(500)
        compose.onNode(isDialog()).captureRoboImage("src/test/screenshots/review_asset_picker_offline.png")
    }
}
