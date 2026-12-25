package fieldvoice.ui.review

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The held confirm half way: the fill shows how far the hold has gone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h2000dp-mdpi", sdk = [35])
class HoldConfirmScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `half way through a hold`() {
        compose.setContent {
            FieldVoiceTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    ReviewScreen(
                        ReviewFixtures.view("hazard-pin"), ReviewFixtures.PLAYBACK, ReviewFixtures.track("hazard-pin"),
                        newId = ReviewFixtures::newId, onRevision = {}, onPlayback = {}, onClose = {},
                    )
                }
            }
        }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(ReviewTags.CONFIRM).performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_MS / 2)
        compose.onNodeWithTag(ReviewTags.CONFIRM).captureRoboImage("src/test/screenshots/review_hold_half.png")
        compose.onNodeWithTag(ReviewTags.CONFIRM).performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)
    }
}
