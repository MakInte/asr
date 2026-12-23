package fieldvoice.ui.review

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.capture.sdk.review.CheckPhase
import fieldvoice.capture.sdk.review.CheckPhoto
import fieldvoice.capture.sdk.review.CheckView
import fieldvoice.capture.sdk.review.DraftPreview
import fieldvoice.core.model.review.Segment
import fieldvoice.core.model.review.Transcript
import fieldvoice.core.model.review.TranscriptCheck
import fieldvoice.core.model.review.TranscriptKind
import fieldvoice.core.model.review.WordEdit
import fieldvoice.core.model.review.Word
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
import kotlin.test.assertNull

/** The transcript check's screen (Rscribe T7.6): what is sent, and what is hidden while driving. */
@RunWith(RobolectricTestRunner::class)
// The default screen: on a sized one a dialog's text field never lets Compose idle under Robolectric
// (see ReviewScreenTest). The screenshots are in CheckTranscriptScreenshotTest.
@Config(sdk = [35])
class CheckTranscriptScreenTest {
    @get:Rule val compose = createComposeRule()

    private var sent: Pair<TranscriptCheck, List<String>>? = null

    @Before fun fixedClock() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
        Locale.setDefault(Locale.US)
    }

    private fun show(v: CheckView, driving: Boolean = false, contrast: FieldVoiceContrast = FieldVoiceContrast.LIGHT) = compose.setContent {
        FieldVoiceTheme(contrast) {
            Surface(color = MaterialTheme.colorScheme.background) {
                CheckTranscriptScreen(v, driving, onSubmit = { c, p -> sent = c to p }, onClose = {})
            }
        }
    }

    @Test fun `a fixed word and a removed photo go out as the check`() {
        show(CheckFixtures.view())
        compose.onNodeWithTag(CheckTags.WORD + "0_3").performClick()
        compose.onNodeWithTag(CheckTags.EDIT_FIELD).performTextReplacement("Elm")
        compose.onNodeWithTag(CheckTags.EDIT_SAVE).performClick()
        compose.onNodeWithTag(CheckTags.LIST).performScrollToNode(hasTestTag(CheckTags.PHOTO + "ph_2"))
        compose.onNodeWithTag(CheckTags.PHOTO + "ph_2").performClick()
        compose.onNodeWithTag(CheckTags.LIST).performScrollToNode(hasTestTag(CheckTags.SUBMIT))
        compose.onNodeWithTag(CheckTags.SUBMIT).performClick()
        val (c, photos) = sent!!
        assertEquals("pole down on Elm street wires low", c.text)
        assertEquals(listOf(WordEdit(0, 3, 4, "Elm")), c.edits)
        assertEquals(listOf("ph_1"), photos)
    }

    @Test fun `an empty word removes it, and what was heard puts it back`() {
        show(CheckFixtures.view())
        compose.onNodeWithTag(CheckTags.WORD + "1_1").performClick()
        compose.onNodeWithTag(CheckTags.EDIT_FIELD).performTextReplacement("")
        compose.onNodeWithTag(CheckTags.EDIT_SAVE).performClick()
        compose.onNodeWithContentDescription("low, removed").assertExists()
        compose.onNodeWithTag(CheckTags.WORD + "1_1").performClick()
        compose.onNodeWithTag(CheckTags.EDIT_HEARD).performClick()
        compose.onNodeWithTag(CheckTags.LIST).performScrollToNode(hasTestTag(CheckTags.SUBMIT))
        compose.onNodeWithTag(CheckTags.SUBMIT).performClick()
        assertEquals(emptyList(), sent!!.first.edits)
    }

    @Test fun `undo all drops every edit`() {
        show(CheckFixtures.view())
        compose.onNodeWithTag(CheckTags.WORD + "0_0").performClick()
        compose.onNodeWithTag(CheckTags.EDIT_FIELD).performTextReplacement("Poles")
        compose.onNodeWithTag(CheckTags.EDIT_SAVE).performClick()
        compose.onNodeWithTag(CheckTags.UNDO_ALL).performClick()
        compose.onNodeWithTag(CheckTags.UNDO_ALL).assertDoesNotExist()
    }

    @Test fun `a refused photo can't be kept`() {
        show(CheckFixtures.view())
        compose.onNodeWithTag(CheckTags.LIST).performScrollToNode(hasTestTag(CheckTags.PHOTO + "ph_3"))
        compose.onNodeWithTag(CheckTags.PHOTO + "ph_3").assertIsOff().assertIsNotEnabled()
        compose.onNodeWithTag(CheckTags.PHOTO + "ph_1").assertIsOn()
        assertEquals(listOf("ph_1"), keptPhotos(CheckFixtures.view().photos, setOf("ph_2")))
    }

    @Test fun `while driving the words and the editor are hidden`() {
        show(CheckFixtures.view(), driving = true)
        compose.onNodeWithTag(CheckTags.DRIVING).assertExists()
        compose.onNodeWithTag(CheckTags.WORD + "0_0").assertDoesNotExist()
        compose.onNodeWithTag(CheckTags.SUBMIT).assertDoesNotExist()
    }

    @Test fun `parking brings the editor back with the edits kept`() {
        var driving by mutableStateOf(false)
        compose.setContent {
            FieldVoiceTheme(FieldVoiceContrast.LIGHT) {
                CheckTranscriptScreen(CheckFixtures.view(), driving, onSubmit = { c, p -> sent = c to p }, onClose = {})
            }
        }
        compose.onNodeWithTag(CheckTags.WORD + "0_3").performClick()
        compose.onNodeWithTag(CheckTags.EDIT_FIELD).performTextReplacement("Elm")
        compose.onNodeWithTag(CheckTags.EDIT_SAVE).performClick()
        driving = true
        compose.onNodeWithTag(CheckTags.WORD + "0_3").assertDoesNotExist()
        driving = false
        compose.onNodeWithContentDescription("Elm, changed from elm").assertExists()
    }

    @Test fun `waiting shows the phone's draft and nothing to send`() {
        show(CheckFixtures.view(CheckPhase.WAITING))
        compose.onNodeWithTag(CheckTags.DRAFT).assertExists()
        compose.onNodeWithTag(CheckTags.SUBMIT).assertDoesNotExist()
        compose.onNodeWithText("Waiting for the server's transcript").assertExists()
    }

    @Test fun `sent, expired and failed say where the report is`() {
        var phase by mutableStateOf(CheckPhase.SENT)
        compose.setContent { FieldVoiceTheme(FieldVoiceContrast.LIGHT) { CheckTranscriptScreen(CheckFixtures.view(phase), false, { _, _ -> }, {}) } }
        compose.onNodeWithText("Check sent").assertExists()
        compose.onNodeWithTag(CheckTags.SUBMIT).assertDoesNotExist()
        phase = CheckPhase.EXPIRED
        compose.onNodeWithText("Too late to check here").assertExists()
        phase = CheckPhase.FAILED
        compose.onNodeWithText("The server didn't accept the check").assertExists()
        assertNull(sent)
    }

}

internal object CheckFixtures {
    /** 2026-12-23T11:00Z. */
    const val DUE = 1_798_023_600_000

    val transcript = Transcript(
        "tr_1", TranscriptKind.FINAL, "parakeet",
        listOf(
            Segment(
                0, 0, 4000, "pole down on elm street",
                listOf(
                    Word("pole", 0, conf = 0.95), Word("down", 400, conf = 0.9), Word("on", 800, conf = 0.97),
                    Word("elm", 1200, conf = 0.42), Word("street", 1600, conf = 0.93),
                ),
            ),
            Segment(1, 4000, 6000, "wires low", listOf(Word("wires", 4000, conf = 0.9), Word("low", 4400, conf = 0.88))),
        ),
    )

    fun view(
        phase: CheckPhase = CheckPhase.TO_CHECK,
        photos: List<CheckPhoto> = listOf(
            CheckPhoto("ph_1", "damage", DUE - 600_000, refused = false),
            CheckPhoto("ph_2", "context", DUE - 500_000, refused = false),
            CheckPhoto("ph_3", "damage", DUE - 400_000, refused = true),
        ),
    ) = CheckView(
        "s1", phase, if (phase == CheckPhase.WAITING) null else TranscriptCheck(transcript, 0.6),
        if (phase == CheckPhase.WAITING) DraftPreview("pole down on helm street", emptyList(), "moonshine") else null,
        DUE, afterReport = false, photos, lastError = null,
    )
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-mdpi", sdk = [35])
class CheckTranscriptScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Before fun fixedClock() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
        Locale.setDefault(Locale.US)
    }

    private fun shot(name: String, contrast: FieldVoiceContrast = FieldVoiceContrast.LIGHT, driving: Boolean = false, phase: CheckPhase = CheckPhase.TO_CHECK) {
        compose.setContent {
            FieldVoiceTheme(contrast) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    CheckTranscriptScreen(CheckFixtures.view(phase), driving, onSubmit = { _, _ -> }, onClose = {})
                }
            }
        }
        compose.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }

    @Test fun `to check`() = shot("check_transcript")

    @Test fun `to check, dark`() = shot("check_transcript_dark", FieldVoiceContrast.DARK)

    @Test fun `while driving`() = shot("check_driving", driving = true)

    @Test fun `waiting with the draft`() = shot("check_waiting", phase = CheckPhase.WAITING)
}
