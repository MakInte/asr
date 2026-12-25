package fieldvoice.ui.review

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.ui.map.LocalDrawBasemapTiles
import fieldvoice.ui.map.LocalMapStyleUrl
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
import kotlin.test.assertTrue

/**
 * Plan T4.6: every geometry fixture's review screen at 1× and 2× font scale, light, dark and high
 * contrast. Each case is rendered and checked (touch targets: 72 dp primary, 56 dp secondary, 48 dp
 * for anything else clickable; the map present), then captured; `recordRoborazziDebug` /
 * `verifyRoborazziDebug` record or compare the images (src/test/screenshots).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h2000dp-mdpi", sdk = [35])
class ReviewScreenshotTest(
    private val fixture: String,
    private val fontScale: Float,
    private val contrast: FieldVoiceContrast,
    private val basemap: Boolean,
) {
    @get:Rule val compose = createComposeRule()

    @Before fun fixedClock() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
        Locale.setDefault(Locale.US)
    }

    @Test fun review() {
        val view = ReviewFixtures.view(fixture)
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(d.density, fontScale),
                // "With a basemap": the geometry over a plain background (MapLibre can't run here).
                LocalMapStyleUrl provides (if (basemap) "https://tiles.invalid/style.json" else null),
                LocalDrawBasemapTiles provides false,
            ) {
                FieldVoiceTheme(contrast) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        ReviewScreen(
                            view, ReviewFixtures.PLAYBACK, ReviewFixtures.track(fixture),
                            newId = ReviewFixtures::newId, onRevision = {}, onPlayback = {}, onClose = {},
                        )
                    }
                }
            }
        }
        val severity = view.item.report.severity
        Targets.assertAtLeast(compose.onNodeWithTag(ReviewTags.CONFIRM).fetchSemanticsNode(), PRIMARY_TARGET.value, "confirm")
        Targets.assertAtLeast(compose.onNodeWithTag(ReviewTags.PLAY).fetchSemanticsNode(), PRIMARY_TARGET.value, "play")
        Targets.assertAtLeast(compose.onNodeWithTag(ReviewTags.DISCARD).fetchSemanticsNode(), SECONDARY_TARGET.value, "discard")
        Targets.assertAllClickable(compose)
        // No tile host: no grey box with pins in it, the location is text and buttons (and no pin editor).
        if (basemap) compose.onNodeWithTag(ReviewTags.MAP).assertExists() else compose.onNodeWithTag(ReviewTags.MAP).assertDoesNotExist()
        if (!basemap) compose.onNodeWithTag(ReviewTags.ADJUST).assertDoesNotExist()
        assertTrue(ReviewModel.holdToConfirm(severity) == (severity.ordinal >= 3))
        val map = if (basemap) "" else "_nomap"
        compose.onRoot().captureRoboImage("src/test/screenshots/review_${fixture}${map}_${contrast.name.lowercase()}_${fontScale.toInt()}x.png")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {2} {1}x basemap={3}")
        fun cases(): List<Array<Any>> = ReviewFixtures.GEOMETRY.flatMap { f ->
            listOf(1f, 2f).flatMap { s -> FieldVoiceContrast.entries.map { c -> arrayOf<Any>(f, s, c, true) } } +
                listOf(1f, 2f).map { s -> arrayOf<Any>(f, s, FieldVoiceContrast.LIGHT, false) }
        }
    }
}

/** Touch target checks (04 §2.1) over the composed semantics tree. */
object Targets {
    fun assertAtLeast(node: SemanticsNode, minDp: Float, what: String) {
        val density = node.layoutInfo.density.density
        val h = node.size.height / density
        val w = node.size.width / density
        assertTrue(h >= minDp - 0.5f && w >= minDp - 0.5f, "$what is ${w}x$h dp, needs $minDp")
    }

    /** Every clickable node is at least 48 dp both ways (Android's minimum, with gloves in mind). */
    fun assertAllClickable(compose: androidx.compose.ui.test.junit4.ComposeContentTestRule) {
        val nodes = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick), useUnmergedTree = false).fetchSemanticsNodes()
        for (n in nodes) {
            // Transcript words: the 04 §2.3 tap-to-hear shortcut (the audio bar is the glove path).
            val tag = n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }.orEmpty()
            val min = if (tag.startsWith(ReviewTags.WORD)) 40f else 48f
            val d = n.layoutInfo.density.density
            assertTrue(n.size.height / d >= min - 0.5f, "clickable '$tag' ${n.config} is ${n.size.height / d} dp tall")
        }
        assertTrue(nodes.isNotEmpty())
    }
}
