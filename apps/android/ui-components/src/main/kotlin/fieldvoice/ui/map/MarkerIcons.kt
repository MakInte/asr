package fieldvoice.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import fieldvoice.ui.theme.FieldVoice
import androidx.compose.ui.graphics.toArgb
import fieldvoice.core.map.OfflineStyle
import org.maplibre.android.maps.Style

/**
 * The shapes the map draws with. Shape tells them apart, never colour alone (APP-FLT-1): an open fault is a filled
 * triangle, a fixed one a circle, a crew alert a square, a pin not yet filed a hollow dashed triangle with a dot,
 * and the scouter a ring with a dot. The theme's fills are close in luminance (and closer still to a colour-blind
 * eye), so the shapes carry the meaning; see ColourBlindMapTest.
 */
internal enum class MarkerShape { TRIANGLE, CIRCLE, SQUARE, PIN, ME }

/**
 * The marker images, drawn here so the style needs no sprite file. [outline] rings every marker in a colour far
 * from any basemap colour (the theme's onSurface), so a marker stands off the map at 3:1 or more whatever its fill;
 * [hollow] fills the pin's and the ring's insides.
 */
internal data class MarkerIcons(
    val open: Color, val fixed: Color, val alert: Color, val me: Color,
    val outline: Color, val hollow: Color, val density: Float,
) {
    fun addTo(style: Style) {
        style.addImage(OfflineStyle.ICON_FAULT_OPEN, bitmap(MarkerShape.TRIANGLE))
        style.addImage(OfflineStyle.ICON_FAULT_FIXED, bitmap(MarkerShape.CIRCLE))
        style.addImage(OfflineStyle.ICON_ALERT, bitmap(MarkerShape.SQUARE))
        style.addImage(OfflineStyle.ICON_PIN, bitmap(MarkerShape.PIN))
        style.addImage(OfflineStyle.ICON_ME, bitmap(MarkerShape.ME))
    }

    fun bitmap(shape: MarkerShape): Bitmap {
        val fill = when (shape) {
            MarkerShape.TRIANGLE, MarkerShape.PIN -> open
            MarkerShape.CIRCLE -> fixed
            MarkerShape.SQUARE -> alert
            MarkerShape.ME -> me
        }
        return markerBitmap(shape, fill.toArgb(), outline.toArgb(), hollow.toArgb(), density)
    }
}

/** The theme's marker icons: fault and alert colours from the theme, the scouter's from the map's palette. */
@Composable
internal fun rememberMarkerIcons(): MarkerIcons {
    val cs = MaterialTheme.colorScheme
    val dark = cs.background.luminance() < 0.5f
    val density = LocalDensity.current.density
    val me = Color(android.graphics.Color.parseColor(if (dark) OfflineStyle.DARK.me else OfflineStyle.LIGHT.me))
    val open = cs.error
    val fixed = FieldVoice.colors.success
    val alert = FieldVoice.colors.warning
    return remember(open, fixed, alert, me, cs.onSurface, cs.surface, density) {
        MarkerIcons(open, fixed, alert, me, outline = cs.onSurface, hollow = cs.surface, density = density)
    }
}

/** One marker, 26 dp square: [fill], ringed by [outline]; [hollow] inside the pin and the ring. */
internal fun markerBitmap(shape: MarkerShape, fill: Int, outline: Int, hollow: Int, density: Float): Bitmap {
    val px = (26 * density).toInt()
    val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val edge = 2f * density
    val inset = edge
    val mid = px / 2f
    val triangle = Path().apply { moveTo(mid, inset); lineTo(px - inset, px - inset); lineTo(inset, px - inset); close() }
    val paint = { style: Paint.Style, color: Int, width: Float ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = style; this.color = color; strokeWidth = width; strokeJoin = Paint.Join.ROUND }
    }
    when (shape) {
        MarkerShape.TRIANGLE -> {
            c.drawPath(triangle, paint(Paint.Style.FILL, fill, 0f))
            c.drawPath(triangle, paint(Paint.Style.STROKE, outline, edge))
        }
        MarkerShape.CIRCLE -> {
            val r = mid - inset
            c.drawCircle(mid, mid, r, paint(Paint.Style.FILL, fill, 0f))
            c.drawCircle(mid, mid, r, paint(Paint.Style.STROKE, outline, edge))
        }
        MarkerShape.SQUARE -> {
            val a = inset + 2 * density
            val b = px - inset - 2 * density
            c.drawRect(a, a, b, b, paint(Paint.Style.FILL, fill, 0f))
            c.drawRect(a, a, b, b, paint(Paint.Style.STROKE, outline, edge))
        }
        MarkerShape.PIN -> {
            c.drawPath(triangle, paint(Paint.Style.FILL, hollow, 0f))
            c.drawPath(triangle, paint(Paint.Style.STROKE, outline, edge * 2.4f))
            c.drawPath(triangle, paint(Paint.Style.STROKE, fill, edge * 1.4f).apply {
                pathEffect = DashPathEffect(floatArrayOf(4 * density, 2.5f * density), 0f)
            })
            c.drawCircle(mid, px * 0.64f, 3 * density, paint(Paint.Style.FILL, fill, 0f))
        }
        MarkerShape.ME -> {
            // Smaller than a fault, so the faults around the scouter stay visible: a ring and a dot.
            val r = mid * 0.62f
            c.drawCircle(mid, mid, r, paint(Paint.Style.FILL, hollow, 0f))
            c.drawCircle(mid, mid, r, paint(Paint.Style.STROKE, outline, edge * 2.6f))
            c.drawCircle(mid, mid, r, paint(Paint.Style.STROKE, fill, edge * 1.4f))
            c.drawCircle(mid, mid, r * 0.42f, paint(Paint.Style.FILL, fill, 0f))
        }
    }
    return bmp
}
