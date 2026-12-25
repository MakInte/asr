package fieldvoice.ui.photo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import java.io.ByteArrayOutputStream
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** A point on a photo as a fraction of its width and height (0..1), so marks fit any size it is drawn at. */
data class At(val x: Float, val y: Float) {
    fun clamp() = At(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
}

/** A mark drawn on a photo (plan 14 T6.11): an arrow, a ring around something, or a short note. */
sealed interface Mark {
    data class Arrow(val from: At, val to: At) : Mark

    /** An ellipse in the box from [a] to [b] (opposite corners): a ring around the thing that matters. */
    data class Ring(val a: At, val b: At) : Mark

    data class Note(val at: At, val text: String) : Mark
}

/**
 * Draws marks the same way on the editor's screen and in the PNG layer that is uploaded: yellow with a dark
 * edge, so they read on bright sky and dark gear alike, sized from the picture's shorter side.
 */
object MarkPainter {
    private const val YELLOW = 0xFFFFD600.toInt()
    private const val EDGE = 0xE6000000.toInt()

    /** Marks shorter than this (a fraction of the shorter side) are taps, not drags, and are dropped. */
    const val MIN_SIZE = 0.03f

    fun draw(canvas: Canvas, width: Int, height: Int, marks: List<Mark>) {
        val unit = min(width, height).toFloat()
        val stroke = unit * 0.012f
        val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = stroke * 2.2f; color = EDGE
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val line = Paint(outline).apply { strokeWidth = stroke; color = YELLOW }
        fun x(a: At) = a.x * width
        fun y(a: At) = a.y * height
        for (m in marks) when (m) {
            is Mark.Arrow -> {
                val path = Path().apply {
                    moveTo(x(m.from), y(m.from)); lineTo(x(m.to), y(m.to))
                    val angle = atan2(y(m.to) - y(m.from), x(m.to) - x(m.from))
                    val head = unit * 0.05f
                    for (side in listOf(-1, 1)) {
                        moveTo(x(m.to), y(m.to))
                        val a = angle + Math.PI + side * Math.PI / 7
                        lineTo(x(m.to) + head * cos(a).toFloat(), y(m.to) + head * sin(a).toFloat())
                    }
                }
                canvas.drawPath(path, outline)
                canvas.drawPath(path, line)
            }
            is Mark.Ring -> {
                val box = RectF(min(x(m.a), x(m.b)), min(y(m.a), y(m.b)), maxOf(x(m.a), x(m.b)), maxOf(y(m.a), y(m.b)))
                canvas.drawOval(box, outline)
                canvas.drawOval(box, line)
            }
            is Mark.Note -> {
                val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = unit * 0.055f; color = Color.BLACK; isFakeBoldText = true }
                val pad = text.textSize * 0.35f
                val w = text.measureText(m.text)
                val left = (x(m.at) - w / 2 - pad).coerceIn(0f, maxOf(0f, width - w - 2 * pad))
                val top = (y(m.at) - text.textSize / 2 - pad).coerceIn(0f, maxOf(0f, height - text.textSize - 2 * pad))
                val box = RectF(left, top, left + w + 2 * pad, top + text.textSize * 1.25f + 2 * pad)
                canvas.drawRoundRect(box, pad, pad, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = YELLOW })
                canvas.drawRoundRect(box, pad, pad, Paint(outline).apply { strokeWidth = stroke * 0.6f })
                canvas.drawText(m.text, left + pad, top + pad + text.textSize, text)
            }
        }
    }

    /** The marks alone on a transparent PNG of the photo's size: the drawing layer, the photo kept as taken. */
    fun layer(width: Int, height: Int, marks: List<Mark>): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp), width, height, marks)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray().also { bmp.recycle() }
    }

    /** Whether a drag from [a] to [b] is long enough to be a mark, on a picture of this aspect. */
    fun isDrag(a: At, b: At, width: Int, height: Int): Boolean =
        hypot((b.x - a.x) * width, (b.y - a.y) * height) >= MIN_SIZE * min(width, height)
}
