package fieldvoice.ui.photo

import android.graphics.BitmapFactory
import android.graphics.Color
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** T6.11: the drawing layer is the marks alone, on a transparent PNG of the photo's size. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class MarksTest {
    @Test fun `the layer is a transparent PNG of the photo's size with the marks where they were drawn`() {
        val png = MarkPainter.layer(400, 300, listOf(Mark.Arrow(At(0.1f, 0.5f), At(0.9f, 0.5f)), Mark.Ring(At(0.4f, 0.1f), At(0.6f, 0.3f))))
        assertTrue(png.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)))
        val bmp = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertEquals(400 to 300, bmp.width to bmp.height)
        assertEquals(0, Color.alpha(bmp.getPixel(5, 5)), "untouched corners stay see-through")
        assertEquals(0, Color.alpha(bmp.getPixel(200, 250)))
        val onArrow = bmp.getPixel(200, 150)
        assertEquals(255, Color.alpha(onArrow))
        assertTrue(Color.red(onArrow) > 200 && Color.green(onArrow) > 180 && Color.blue(onArrow) < 80, "yellow: ${Integer.toHexString(onArrow)}")
        // The ring's top edge, at its middle.
        assertTrue(Color.alpha(bmp.getPixel(200, 30)) > 0)
    }

    @Test fun `a note stays on the picture even at its edge`() {
        val bmp = BitmapFactory.decodeByteArray(MarkPainter.layer(300, 200, listOf(Mark.Note(At(1f, 1f), "Cracked crossarm"))).let { it }, 0,
            MarkPainter.layer(300, 200, listOf(Mark.Note(At(1f, 1f), "Cracked crossarm"))).size)
        assertTrue(Color.alpha(bmp.getPixel(295, 195)) > 0)
    }

    @Test fun `a tap is not a drag`() {
        assertFalse(MarkPainter.isDrag(At(0.5f, 0.5f), At(0.505f, 0.505f), 2048, 1536))
        assertTrue(MarkPainter.isDrag(At(0.5f, 0.5f), At(0.55f, 0.5f), 2048, 1536))
    }
}
