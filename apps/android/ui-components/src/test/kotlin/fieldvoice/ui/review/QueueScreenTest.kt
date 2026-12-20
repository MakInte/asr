package fieldvoice.ui.review

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.capture.sdk.review.QueueReport
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import java.util.TimeZone
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-mdpi", sdk = [35])
class QueueScreenTest {
    @get:Rule val compose = createComposeRule()

    private var confirmed: List<QueueReport>? = null
    private var opened: String? = null

    @Before fun fixedClock() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
        Locale.setDefault(Locale.US)
    }

    private fun show(contrast: FieldVoiceContrast = FieldVoiceContrast.LIGHT, network: NetworkKind = NetworkKind.MOBILE) = compose.setContent {
        FieldVoiceTheme(contrast) {
            Surface(color = MaterialTheme.colorScheme.background) {
                QueueScreen(
                    ReviewFixtures.queue(), network, wifiOnly = true, nowUtcMs = ReviewFixtures.RECORDED_UTC_MS,
                    onOpen = { opened = it }, onReviewAll = {}, onConfirmSelected = { confirmed = it }, onSendOnMobileData = {}, onClose = {},
                )
            }
        }
    }

    @Test fun `batch confirm takes only the low-severity reports picked, high ones stay out`() {
        show()
        compose.onNodeWithTag(QueueTags.SELECT).performClick()
        compose.onNodeWithTag(QueueTags.ROW + "s3").performClick()
        compose.onNodeWithTag(QueueTags.ROW + "s4").performClick()
        compose.onNodeWithTag(QueueTags.ROW + "s2").performClick() // high: opens instead of selecting
        assertEquals("rpt_s2", opened)
        Targets.assertAtLeast(compose.onNodeWithTag(QueueTags.CONFIRM_SELECTED).fetchSemanticsNode(), PRIMARY_TARGET.value, "confirm selected")
        compose.onNodeWithTag(QueueTags.CONFIRM_SELECTED).performClick()
        assertEquals(listOf("rpt_s3", "rpt_s4"), confirmed!!.map { it.reportId })
    }

    @Test fun `mobile data is offered while uploads wait for Wi-Fi`() {
        show(network = NetworkKind.MOBILE)
        compose.onAllNodesWithTag(QueueTags.SEND_ON_MOBILE).assertCountEquals(1)
        compose.onAllNodes(hasTestTag(QueueTags.REVIEW_ALL)).assertCountEquals(1)
    }

    @Test fun `a recording waiting for its result shows the phone's draft (T5_17)`() {
        show()
        compose.onNodeWithTag(QueueTags.DRAFT + "s1", useUnmergedTree = true).assertTextEquals("Draft: transformer humming loud on pole forty two by the school")
        compose.onAllNodes(hasTestTag(QueueTags.DRAFT + "s2"), useUnmergedTree = true).assertCountEquals(0)
    }

    // Tall enough that the lazy list composes every row: the design's cards are taller than the old rows.
    @Config(qualifiers = "w400dp-h2400dp-mdpi")
    @Test fun `each row says its step in words and names untitled reports by time`() {
        show()
        compose.onNodeWithTag(QueueTags.STAGE + "s1", useUnmergedTree = true).assertTextEquals("Uploading")
        compose.onNodeWithTag(QueueTags.STEP + "s1", useUnmergedTree = true).assertTextEquals("Step 1 of 5")
        compose.onNodeWithTag(QueueTags.STAGE + "s7", useUnmergedTree = true).assertTextEquals("Nothing to report found")
        compose.onAllNodes(hasTestTag(QueueTags.STEP + "s7"), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("Report from", substring = true).assertCountEquals(2)
        compose.onAllNodesWithText("●", substring = true).assertCountEquals(0)
    }

    @Test fun `screenshot light`() = capture(FieldVoiceContrast.LIGHT)

    @Test fun `screenshot dark`() = capture(FieldVoiceContrast.DARK)

    @Test fun `screenshot high contrast`() = capture(FieldVoiceContrast.HIGH)

    private fun capture(c: FieldVoiceContrast) {
        show(c)
        Targets.assertAllClickable(compose)
        compose.onRoot().captureRoboImage("src/test/screenshots/queue_${c.name.lowercase()}_1x.png")
    }
}
