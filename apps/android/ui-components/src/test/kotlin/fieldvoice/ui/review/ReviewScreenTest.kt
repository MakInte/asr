package fieldvoice.ui.review

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.semantics.SemanticsActions
import fieldvoice.capture.sdk.review.ReviewView
import fieldvoice.core.model.review.Revision
import androidx.compose.runtime.CompositionLocalProvider
import fieldvoice.ui.map.LocalDrawBasemapTiles
import fieldvoice.ui.map.LocalMapStyleUrl
import fieldvoice.ui.theme.FieldVoiceTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The review screen's actions become the right revisions (08 §6.4), with the 04 §2.3 safeguards. */
@RunWith(RobolectricTestRunner::class)
// The default screen: on a very tall one (w400dp-h2000dp) a dialog's text field never lets Compose idle
// under Robolectric. Controls below the fold are scrolled to.
@Config(sdk = [35])
class ReviewScreenTest {
    @get:Rule val compose = createComposeRule()

    private val revisions = mutableListOf<Revision>()
    private val commands = mutableListOf<PlaybackCommand>()

    /** [basemap]: as if a tile host were configured (the tiles themselves aren't drawn under Robolectric). */
    private fun show(v: ReviewView, fixture: String = "hazard-pin", basemap: Boolean = true, assets: AssetFinder? = null) = compose.setContent {
        CompositionLocalProvider(LocalMapStyleUrl provides (if (basemap) TEST_STYLE else null), LocalDrawBasemapTiles provides false, LocalAssetFinder provides assets) {
            FieldVoiceTheme {
                ReviewScreen(v, ReviewFixtures.PLAYBACK, ReviewFixtures.track(fixture), ReviewFixtures::newId, { revisions += it }, { commands += it }, {})
            }
        }
    }

    @Test fun `without a basemap candidates are named buttons, with no grey map and no pin editor`() {
        show(ReviewFixtures.view("candidates"), "candidates", basemap = false)
        compose.onNodeWithTag(ReviewTags.MAP).assertDoesNotExist()
        compose.onNodeWithTag(ReviewTags.ADJUST).assertDoesNotExist()
        scrollTo(ReviewTags.CANDIDATE + "A").assertTextEquals("A: Griggs Reservoir substation")
        scrollTo(ReviewTags.CANDIDATE + "B").assertTextEquals("B: Antrim Lake substation").performClick()
        assertIs<Revision.PinMove>(revisions.single())
    }

    @Test fun `the wider fields show the dispatcher's line, road, crew, equipment, the note and the photos named`() {
        show(ReviewFixtures.view("hazard-wide"), "hazard-wide")
        compose.onNodeWithTag(ReviewTags.HEADLINE).assertTextEquals("Tree on line at P-4410 on County Road 9, road blocked")
        for (text in listOf("Road", "blocked", "Crew needed", "Equipment", "bucket truck, chipper", "Note for the crew")) {
            compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasText(text))
        }
        scrollTo(ReviewTags.PHOTO_REFS)
        compose.onNodeWithText("Photos you mentioned").assertExists()
        compose.onNodeWithText("Photo 2").assertExists()
        compose.onNodeWithText("the wire under the oak").assertExists()
    }

    @Test fun `a report without them shows no headline and no photos named`() {
        show(ReviewFixtures.view("hazard-pin"))
        compose.onNodeWithTag(ReviewTags.HEADLINE).assertDoesNotExist()
        compose.onNodeWithTag(ReviewTags.PHOTO_REFS).assertDoesNotExist()
    }

    @Test fun `without a basemap an unclear location says who can set it`() {
        show(ReviewFixtures.view("unresolved"), "unresolved", basemap = false)
        compose.onNodeWithTag(ReviewTags.ADJUST).assertDoesNotExist()
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasText("office dashboard", substring = true))
    }

    @Test fun `an answer is read with its source, with nothing to confirm, edit or place`() {
        val v = ReviewFixtures.view("answer-refused")
        show(v, "unresolved")
        compose.onNodeWithTag(ReviewTags.ANSWER).assertExists()
        compose.onNodeWithText(v.item.report.spokenSummary).assertExists()
        compose.onNodeWithText("Source: No company document covers this").assertExists()
        compose.onNodeWithTag(ReviewTags.CONFIRM).assertDoesNotExist()
        compose.onNodeWithTag(ReviewTags.DISCARD).assertDoesNotExist()
        compose.onNodeWithTag(ReviewTags.LOCATION).assertDoesNotExist()
        compose.onNodeWithTag(ReviewTags.CHIP + "severity").assertDoesNotExist()
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasText("Tap a word to hear it."))
        assertEquals(false, ReviewModel.canEdit(v))
    }

    @Test fun `candidate names come from the explanation, a letter it doesn't name has none`() {
        assertEquals(
            mapOf("A" to "Griggs Reservoir substation", "B" to "Antrim Lake substation"),
            ReviewModel.candidateNames("Two substations near you are by a lake: A, Griggs Reservoir substation (70%), and B, Antrim Lake substation (30%). Pick one."),
        )
        assertEquals(emptyMap(), ReviewModel.candidateNames("Two places match. Pick one."))
        assertEquals(emptyMap(), ReviewModel.candidateNames(null))
    }

    @Test fun `a low-severity confirm is one tap, made on the stored version via the screen`() {
        val v = ReviewFixtures.view("cloud")
        show(v, "cloud")
        compose.onNodeWithTag(ReviewTags.CONFIRM).performClick()
        val c = assertIs<Revision.Confirm>(revisions.single())
        assertEquals(Revision.Via.SCREEN, c.via)
        assertEquals(v.version, c.baseVersion)
        assertEquals(v.reportId, c.reportId.value)
    }

    @Test fun `a high-severity confirm needs a hold, and a short press does nothing`() {
        show(ReviewFixtures.view("hazard-pin"))
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(ReviewTags.CONFIRM).performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithTag(ReviewTags.CONFIRM).performTouchInput { up() }
        compose.mainClock.advanceTimeBy(2000)
        assertTrue(revisions.isEmpty(), "released early: $revisions")

        compose.onNodeWithTag(ReviewTags.CONFIRM).performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_MS + 200)
        compose.onNodeWithTag(ReviewTags.CONFIRM).performTouchInput { up() }
        compose.mainClock.advanceTimeBy(100)
        assertIs<Revision.Confirm>(revisions.single())
    }

    @Test fun `confirm reads the same either way, and a held one says how long under it`() {
        show(ReviewFixtures.view("hazard-pin"))
        compose.onNodeWithTag(ReviewTags.CONFIRM).assertTextEquals("Confirm and send")
        compose.onNodeWithTag(ReviewTags.HOLD_HINT).assertTextEquals("Press and hold for about 1 second to send.")
    }

    @Test fun `a one-tap confirm has no hold hint`() {
        show(ReviewFixtures.view("cloud"), "cloud")
        compose.onNodeWithTag(ReviewTags.CONFIRM).assertTextEquals("Confirm and send")
        compose.onNodeWithTag(ReviewTags.HOLD_HINT).assertDoesNotExist()
    }

    @Test fun `a screen reader confirms a held button with its click action`() {
        show(ReviewFixtures.view("hazard-pin"))
        compose.onNodeWithTag(ReviewTags.CONFIRM).performSemanticsAction(SemanticsActions.OnClick)
        assertIs<Revision.Confirm>(revisions.single())
    }

    @Test fun `a shaky report says best guess, a sure one shows no badge, and neither a bare percentage`() {
        show(ReviewFixtures.view("candidates"), "candidates") // overall 0.7
        compose.onNodeWithContentDescription("Best guess, 70% sure. Check it.").assertExists()
        compose.onAllNodesWithText("% sure", substring = true).assertCountEquals(0)
    }

    @Test fun `a sure report has no confidence badge`() {
        show(ReviewFixtures.view("hazard-pin")) // overall 0.9
        compose.onAllNodesWithText("Best guess", substring = true).assertCountEquals(0)
    }

    @Test fun `movement says how far, never how fast`() {
        show(ReviewFixtures.view("corridor"), "corridor")
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasText("while recording", substring = true))
        compose.onNodeWithText("while recording", substring = true).assertExists()
        compose.onAllNodesWithText("mph", substring = true).assertCountEquals(0)
    }

    @Test fun `escalation is offered when the policy offers it`() {
        show(ReviewFixtures.view("hazard-pin"))
        compose.onNodeWithTag(ReviewTags.ESCALATE).performClick()
        assertTrue(assertIs<Revision.Confirm>(revisions.single()).escalate)
    }

    /** Runs [ms] of frames by hand, letting the main looper run what each frame posts. */
    private fun frames(ms: Long) {
        val until = compose.mainClock.currentTime + ms
        while (compose.mainClock.currentTime < until) {
            compose.mainClock.advanceTimeByFrame()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun `a discard can be undone, and goes out after its window`() {
        show(ReviewFixtures.view("cloud"), "cloud")
        // The window is counted on frames: the clock runs by hand (clicks go through semantics, which
        // needs no clock).
        compose.mainClock.autoAdvance = false
        fun click(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
        click(ReviewTags.DISCARD)
        frames(1000)
        click(ReviewTags.UNDO)
        frames(DISCARD_UNDO_MS + 1000)
        assertTrue(revisions.isEmpty())

        click(ReviewTags.DISCARD)
        frames(DISCARD_UNDO_MS - 500)
        assertTrue(revisions.isEmpty(), "not before the window ends")
        frames(1000)
        assertIs<Revision.Discard>(revisions.single())
    }

    private fun scrollTo(tag: String): androidx.compose.ui.test.SemanticsNodeInteraction {
        compose.onNodeWithTag(ReviewTags.LIST).performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
    }

    @Test fun `picking a candidate moves the pin there`() {
        show(ReviewFixtures.view("candidates"), "candidates")
        scrollTo(ReviewTags.CANDIDATE + "B").performClick()
        val p = assertIs<Revision.PinMove>(revisions.single())
        assertEquals(40.11906, p.lat)
        assertEquals(-83.02478, p.lon)
    }

    @Test fun `the pin editor sends where the worker left the pin`() {
        show(ReviewFixtures.view("unresolved"), "unresolved")
        scrollTo(ReviewTags.ADJUST).performClick()
        compose.onNodeWithTag(ReviewTags.USE_LOCATION).performClick()
        val p = assertIs<Revision.PinMove>(revisions.single())
        // Unresolved starts at the worker's last position (no pin to start from).
        assertEquals(39.9725, p.lat, 1e-9)
    }

    @Test fun `severity can only be raised by the worker`() {
        show(ReviewFixtures.view("hazard-pin"))
        scrollTo(ReviewTags.CHIP + "severity").performClick()
        compose.onNodeWithText("Low").assertIsNotEnabled()
        compose.onNodeWithText("Critical").performClick()
        val e = assertIs<Revision.FieldEdit>(revisions.single())
        assertEquals(Revision.SEVERITY, e.path)
        assertEquals(JsonPrimitive("critical"), e.value)
    }

    @Test fun `a text field chip edits that field`() {
        show(ReviewFixtures.view("screen-only"), "screen-only")
        scrollTo(ReviewTags.CHIP + "notes").performClick()
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("glass cracked")
        compose.onNodeWithText("Save").performClick()
        val e = assertIs<Revision.FieldEdit>(revisions.single())
        assertEquals("/fields/notes", e.path)
        assertEquals(JsonPrimitive("glass cracked"), e.value)
    }

    @Test fun `tapping a word plays from a second before it, holding it corrects it`() {
        show(ReviewFixtures.view("screen-only"), "screen-only")
        // "seal's" is word 9 (t 4200 ms, conf 0.38: marked uncertain).
        scrollTo(ReviewTags.WORD + "0_9").performClick()
        assertEquals(PlaybackCommand.PlayFrom(3200), commands.last())
        compose.onNodeWithTag(ReviewTags.WORD + "0_9").performTouchInput { longClick() }
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("seal is")
        compose.onNodeWithText("Save").performClick()
        val f = assertIs<Revision.WordFix>(revisions.single())
        assertEquals(listOf(0, 9, 10, "seal is"), listOf(f.segment, f.fromWord, f.toWord, f.text))
    }

    /** Records where the picker asked from; answers with three streetlights nearest first. */
    private class Finder(val fresh: Boolean = true) : AssetFinder {
        val asked = mutableListOf<Triple<Double, Double, String?>>()
        override suspend fun near(lat: Double, lon: Double, preferType: String?): AssetChoices {
            asked += Triple(lat, lon, preferType)
            return AssetChoices(
                listOf(AssetChoice("SL-20817", "streetlight", null, 6.0), AssetChoice("SL-20818", "streetlight", "Oak & 3rd", 40.0), AssetChoice("SL-31002", "streetlight", null, 700.0)),
                listOf("© OpenStreetMap contributors"), fresh,
            )
        }
    }

    @Test fun `the asset chip lists nearby assets from the report's pin and a tap saves one`() {
        val finder = Finder()
        show(ReviewFixtures.view("implicit"), assets = finder)
        scrollTo(ReviewTags.CHIP + "asset_id").performClick()
        compose.waitForIdle()
        assertEquals(Triple(39.96547, -82.99316, null), finder.asked.single())
        compose.onNodeWithText("✓ SL-20817").assertExists()
        compose.onNodeWithText("2,300 ft").assertDoesNotExist()
        compose.onNodeWithText("© OpenStreetMap contributors").assertExists()
        compose.onNodeWithTag(AssetPickerTags.row("SL-20818")).performClick()
        val e = assertIs<Revision.FieldEdit>(revisions.single())
        assertEquals("/fields/asset_id", e.path)
        assertEquals(JsonPrimitive("SL-20818"), e.value)
    }

    @Test fun `saying or typing the number narrows the list, and an unknown id can still be saved`() {
        show(ReviewFixtures.view("implicit"), assets = Finder(fresh = false))
        scrollTo(ReviewTags.CHIP + "asset_id").performClick()
        compose.onNodeWithText("No connection: these are the last assets found here").assertExists()
        compose.onNodeWithTag(AssetPickerTags.FIELD).performTextReplacement("three one oh oh two")
        compose.onNodeWithTag(AssetPickerTags.row("SL-31002")).assertExists()
        compose.onNodeWithTag(AssetPickerTags.row("SL-20817")).assertDoesNotExist()
        compose.onNodeWithTag(AssetPickerTags.FIELD).performTextReplacement("SL-99999")
        compose.onNodeWithText("None nearby match. Save keeps what you typed; the server checks it.").assertExists()
        compose.onNodeWithText("Save").performClick()
        assertEquals(JsonPrimitive("SL-99999"), assertIs<Revision.FieldEdit>(revisions.single()).value)
    }

    @Test fun `without a finder the asset id is a plain text field`() {
        show(ReviewFixtures.view("implicit"))
        scrollTo(ReviewTags.CHIP + "asset_id").performClick()
        compose.onNodeWithTag(AssetPickerTags.FIELD).assertDoesNotExist()
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("SL-1")
        compose.onNodeWithText("Save").performClick()
        assertEquals(JsonPrimitive("SL-1"), assertIs<Revision.FieldEdit>(revisions.single()).value)
    }

    private companion object {
        const val TEST_STYLE = "https://tiles.invalid/style.json"
    }
}
