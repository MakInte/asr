package fieldvoice.ui.photo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.ui.review.Targets
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** T6.11: the markup editor at 1× and 2× font in every contrast; drawing, notes, undo, save and skip. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-mdpi", sdk = [35])
class PhotoMarkupScreenshotTest(private val fontScale: Float, private val contrast: FieldVoiceContrast) {
    @get:Rule val compose = createComposeRule()

    private var saved: List<Mark>? = null
    private var skipped = 0

    private fun show(initial: List<Mark> = emptyList()) = compose.setContent {
        val d = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
            FieldVoiceTheme(contrast) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    PhotoMarkup(PHOTO.asImageBitmap(), onDone = { saved = it }, onSkip = { skipped++ }, initial = initial)
                }
            }
        }
    }

    @Test fun marked() {
        show(SAMPLE)
        Targets.assertAllClickable(compose)
        compose.onRoot().captureRoboImage("src/test/screenshots/markup_${contrast.name.lowercase()}_${fontScale.toInt()}x.png")
        compose.onNodeWithTag(PhotoMarkupTags.SAVE).performClick()
        assertEquals(SAMPLE, saved)
    }

    @Test fun `drag draws, a tap with Note places a note, undo takes the last one off`() {
        if (fontScale != 1f || contrast != FieldVoiceContrast.LIGHT) return
        show()
        compose.onNodeWithTag(PhotoMarkupTags.SAVE).assertIsNotEnabled()
        compose.onNodeWithTag(PhotoMarkupTags.CANVAS).performTouchInput { swipe(Offset(width * 0.2f, height * 0.8f), Offset(width * 0.6f, height * 0.3f)) }
        compose.onNodeWithText("Ring").performClick()
        compose.onNodeWithTag(PhotoMarkupTags.CANVAS).performTouchInput { swipe(Offset(width * 0.5f, height * 0.1f), Offset(width * 0.8f, height * 0.4f)) }
        // A tiny drag is a slip, not a mark.
        compose.onNodeWithTag(PhotoMarkupTags.CANVAS).performTouchInput { swipe(Offset(width * 0.5f, height * 0.5f), Offset(width * 0.501f, height * 0.5f)) }
        compose.onNodeWithText("Note").performClick()
        compose.onNodeWithTag(PhotoMarkupTags.CANVAS).performTouchInput { click(Offset(width * 0.3f, height * 0.2f)) }
        compose.onNodeWithTag(PhotoMarkupTags.NOTE_FIELD).performTextInput("Cracked insulator")
        compose.onNodeWithTag(PhotoMarkupTags.NOTE_ADD).performClick()
        compose.onNodeWithTag(PhotoMarkupTags.UNDO).performClick()
        compose.onNodeWithTag(PhotoMarkupTags.SAVE).performClick()
        val marks = assertNotNull(saved)
        assertEquals(2, marks.size)
        val arrow = assertIs<Mark.Arrow>(marks[0])
        assertTrue(arrow.from.x < arrow.to.x && arrow.from.y > arrow.to.y, "tail to head: $arrow")
        assertIs<Mark.Ring>(marks[1])
    }

    @Test fun `skip keeps the photo without marks`() {
        if (fontScale != 1f || contrast != FieldVoiceContrast.LIGHT) return
        show()
        compose.onNodeWithTag(PhotoMarkupTags.SKIP).performClick()
        assertEquals(1, skipped)
        assertEquals(null, saved)
    }

    companion object {
        val SAMPLE = listOf(
            Mark.Arrow(At(0.15f, 0.85f), At(0.45f, 0.45f)),
            Mark.Ring(At(0.45f, 0.2f), At(0.75f, 0.55f)),
            Mark.Note(At(0.6f, 0.8f), "Cracked insulator"),
        )

        /** A stand-in photo: sky to ground. */
        val PHOTO: Bitmap by lazy {
          Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawRect(0f, 0f, 400f, 300f, Paint().apply {
                shader = LinearGradient(0f, 0f, 0f, 300f, 0xFF6FA8DC.toInt(), 0xFF4E5B31.toInt(), Shader.TileMode.CLAMP)
            })
          }
        }

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{1} {0}x")
        fun cases(): List<Array<Any>> = listOf(1f, 2f).flatMap { s -> FieldVoiceContrast.entries.map { c -> arrayOf<Any>(s, c) } }
    }
}
