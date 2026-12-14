package fieldvoice.ui.review

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.capture.sdk.review.DraftPreview
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import java.util.TimeZone
import kotlin.test.assertEquals

/**
 * Plan T5.17: the review screen of an urgent placeholder (the server's not-ready answer, T3.6: a report but
 * no transcript yet) shows the phone's draft, marked as a draft, at 1× and 2× font scale in every contrast.
 * Its words play from their time; the touch-target checks of [ReviewScreenshotTest] apply.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h2000dp-mdpi", sdk = [35])
class DraftPreviewScreenshotTest(private val fontScale: Float, private val contrast: FieldVoiceContrast) {
    @get:Rule val compose = createComposeRule()

    @Before fun fixedClock() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
        Locale.setDefault(Locale.US)
    }

    @Test fun review() {
        val base = ReviewFixtures.view("hazard-urgent")
        val view = base.copy(item = base.item.copy(transcript = null), draft = DRAFT)
        val played = mutableListOf<PlaybackCommand>()
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                FieldVoiceTheme(contrast) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        ReviewScreen(
                            view, ReviewFixtures.PLAYBACK, ReviewFixtures.track("hazard-pin"),
                            newId = ReviewFixtures::newId, onRevision = {}, onPlayback = { played += it }, onClose = {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(ReviewTags.DRAFT).assertExists()
        compose.onNodeWithText("Draft").assertExists()
        Targets.assertAllClickable(compose)
        compose.onRoot().captureRoboImage("src/test/screenshots/review_draft_${contrast.name.lowercase()}_${fontScale.toInt()}x.png")

        // "arcing" starts at 3.1 s: played from a second before it.
        compose.onNodeWithTag(ReviewTags.WORD + "draft_6").performClick()
        assertEquals(listOf<PlaybackCommand>(PlaybackCommand.PlayFrom(2_100)), played)
    }

    companion object {
        private val WORDS = listOf(
            "urgent" to 400L, "wire" to 900L, "down" to 1_200L, "across" to 1_500L, "elm" to 1_900L, "street" to 2_200L,
            "arcing" to 3_100L, "right" to 3_600L, "in" to 3_850L, "front" to 3_950L, "of" to 4_250L, "me" to 4_400L,
        ).map { (w, t) -> DraftPreview.Word(w, t, if (w == "elm") 0.41f else 0.9f) }

        val DRAFT = DraftPreview(
            text = WORDS.joinToString(" ") { it.w }, words = WORDS,
            modelId = "sherpa-onnx-nemo-streaming-fast-conformer-transducer-en-480ms-int8",
        )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{1} {0}x")
        fun cases(): List<Array<Any>> = listOf(1f, 2f).flatMap { s -> FieldVoiceContrast.entries.map { c -> arrayOf<Any>(s, c) } }
    }
}
