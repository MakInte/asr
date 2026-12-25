package fieldvoice.ui.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.hypot

/** Colours of one map drawing; from the theme by default (light, dark and high contrast). */
data class MapColors(
    val background: Color,
    val estimate: Color,
    val onEstimate: Color,
    val candidate: Color,
    val track: Color,
    val label: Color,
)

@Composable
fun mapColors(): MapColors = MaterialTheme.colorScheme.let {
    MapColors(it.surfaceVariant, it.primary, it.onPrimary, it.tertiary, it.outline, it.onSurface)
}

/**
 * One report's location on a map (04 §3.3), fitted to everything it draws. A tap shows the faint
 * dotted 95 % contour (rule 2: never a crisp edge by default) or, on a ghost pin, picks that candidate.
 * The radius as text and the actions are the caller's (they stay readable at 200 % font scale).
 */
@Composable
fun GeometryMap(
    view: GeometryView,
    modifier: Modifier = Modifier,
    onPickCandidate: ((Int) -> Unit)? = null,
    // A pin rises ~40 dp above its tip: room for it at the edges.
    padding: Dp = 44.dp,
) {
    val colors = mapColors()
    val measurer = rememberTextMeasurer()
    var contour by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier.semantics { contentDescription = view.accessibility }) {
        val w = maxWidth.value
        val h = maxHeight.value
        val projection = remember(view, w, h) { MapProjection.fit(view.extent(), w, h, padding.value) }
        val style = LocalMapStyleUrl.current
        Box(Modifier.fillMaxSize().background(colors.background))
        if (style != null && projection != null && LocalDrawBasemapTiles.current) Basemap(style, projection, Modifier.fillMaxSize())
        if (projection != null) {
            Canvas(
                Modifier.fillMaxSize().pointerInput(view, projection) {
                    detectTapGestures { tap ->
                        val hit = view.candidates.indexOfFirst { c ->
                            val (x, y) = projection.toDp(c.at)
                            hypot(x * density - tap.x, y * density - tap.y) < 32.dp.toPx()
                        }
                        if (hit >= 0 && onPickCandidate != null) onPickCandidate(hit) else contour = !contour
                    }
                },
            ) { drawGeometry(view, projection, colors, measurer, contour) }
        }
    }
}

/**
 * The pin editor (04 §2.3 item 3 "Adjust"): drag anywhere to move the pin (a relative drag, so a glove
 * never has to hit it), over the report's geometry faded. [onMove] gets each new position.
 */
@Composable
fun PinAdjustMap(
    pin: LatLon,
    context: GeometryView,
    zoomDelta: Double,
    onMove: (LatLon) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = mapColors()
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.semantics { contentDescription = "Map. Drag to move the pin." }) {
        val w = maxWidth.value
        val h = maxHeight.value
        // The camera is fitted once to the report's extent and the starting pin, then only zoomed.
        val base = remember(context, w, h) {
            MapProjection.fit(context.extent() + (pin to 0.0), w, h, 48f) ?: MapProjection(pin, 17.0, w, h)
        }
        val projection = base.withZoom(base.zoom + zoomDelta)
        val style = LocalMapStyleUrl.current
        Box(Modifier.fillMaxSize().background(colors.background))
        if (style != null && LocalDrawBasemapTiles.current) Basemap(style, projection, Modifier.fillMaxSize())
        val latest by rememberUpdatedState(pin)
        Canvas(
            Modifier.fillMaxSize().pointerInput(projection) {
                // Accumulated within one drag: the caller's state catches up a frame later.
                var current = latest
                detectDragGestures(onDragStart = { current = latest }) { change, drag ->
                    change.consume()
                    val (x, y) = projection.toDp(current)
                    current = projection.fromDp(x + drag.x / density, y + drag.y / density)
                    onMove(current)
                }
            },
        ) {
            drawGeometry(context.copy(marker = null, markerStyle = MarkerStyle.NONE), projection, colors.copy(estimate = colors.estimate.copy(alpha = 0.5f)), measurer, false)
            val (x, y) = projection.toDp(pin)
            drawPin(Offset(x * density, y * density), colors.estimate, colors.onEstimate, hollow = false)
        }
    }
}

private fun DrawScope.px(p: Pair<Float, Float>) = Offset(p.first * density, p.second * density)

internal fun DrawScope.drawGeometry(v: GeometryView, proj: MapProjection, c: MapColors, measurer: TextMeasurer, contour: Boolean) {
    // The worker's track: where they were (04 §2.3 item 3), under everything else.
    if (v.track.size >= 2) {
        val path = Path()
        v.track.forEachIndexed { i, p -> px(proj.toDp(p)).let { if (i == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) } }
        drawPath(path, c.track, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    v.track.lastOrNull()?.let { drawCircle(c.track, 5.dp.toPx(), px(proj.toDp(it))) }

    // Extent: fuzzy fills, 95 % faint under the 68 % (rule 2), and an optional dotted 95 % contour.
    for (f in v.fuzzy.sortedByDescending { it.level }) {
        val center = px(proj.toDp(f.center))
        val r = (proj.metersToDp(f.radiusM, f.center.lat) * density).coerceAtLeast(2f)
        val a = if (f.level == 68) 0.38f else 0.20f
        drawCircle(
            Brush.radialGradient(listOf(c.estimate.copy(alpha = a), c.estimate.copy(alpha = a * 0.7f), Color.Transparent), center, r),
            r, center,
        )
        if (contour && f.level == 95) {
            drawCircle(c.estimate.copy(alpha = 0.8f), r, center, style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))))
        }
    }

    // Clouds the server shaped (a band, a ring): flat fills, 95 % faint under the 68 %, holes left open.
    for (r in v.regions.sortedByDescending { it.level }) {
        val path = Path().apply {
            fillType = PathFillType.EvenOdd
            for (ring in r.rings) {
                ring.forEachIndexed { i, p -> px(proj.toDp(p)).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } }
                close()
            }
        }
        val a = if (r.level == 68) 0.38f else 0.20f
        drawPath(path, c.estimate.copy(alpha = a))
        // A soft edge (rule 2: no crisp outline): a wide, fainter stroke straddling the boundary.
        drawPath(path, c.estimate.copy(alpha = a * 0.5f), style = Stroke(6.dp.toPx(), join = StrokeJoin.Round))
        if (contour && r.level == 95) {
            drawPath(path, c.estimate.copy(alpha = 0.8f), style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))))
        }
    }

    // A corridor: the road itself, densest at the most likely point, fading toward the ends; a dashed
    // centre line marks the tolerance band's extent.
    v.corridor?.let { cor ->
        if (cor.line.size >= 2) {
            val pts = cor.line.map { px(proj.toDp(it)) }
            val cum = FloatArray(pts.size)
            for (i in 1 until pts.size) cum[i] = cum[i - 1] + (pts[i] - pts[i - 1]).getDistance()
            val total = cum.last().coerceAtLeast(1f)
            val peakAt = cor.peak?.let { p -> px(proj.toDp(p)) }
                ?.let { pk -> cum[pts.indices.minBy { (pts[it] - pk).getDistance() }] } ?: (total / 2)
            val span = maxOf(peakAt, total - peakAt).coerceAtLeast(1f)
            for (i in 1 until pts.size) {
                val mid = (cum[i - 1] + cum[i]) / 2
                val a = 0.15f + 0.6f * (1 - abs(mid - peakAt) / span)
                drawLine(c.estimate.copy(alpha = a), pts[i - 1], pts[i], 16.dp.toPx(), cap = StrokeCap.Round)
            }
            val path = Path().apply { pts.forEachIndexed { i, o -> if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y) } }
            drawPath(path, c.label.copy(alpha = 0.7f), style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))))
        }
    }

    // Ghost pins, lettered.
    for (cand in v.candidates) {
        val at = px(proj.toDp(cand.at))
        drawPin(at, c.candidate.copy(alpha = 0.75f), c.onEstimate, hollow = true)
        val text = measurer.measure(cand.label, TextStyle(color = c.label, fontSize = 14.sp, fontWeight = FontWeight.Bold))
        drawText(text, topLeft = Offset(at.x + 14.dp.toPx(), at.y - 34.dp.toPx()))
    }

    // The best estimate, styled by precision (rule 3).
    v.marker?.let { m ->
        val at = px(proj.toDp(m))
        when (v.markerStyle) {
            MarkerStyle.SOLID -> drawPin(at, c.estimate, c.onEstimate, hollow = false)
            MarkerStyle.HOLLOW -> drawPin(at, c.estimate, c.onEstimate, hollow = true)
            MarkerStyle.APPROX -> {
                drawDiamond(at, c.estimate, c.onEstimate)
                val text = measurer.measure("approx.", TextStyle(color = c.label, fontSize = 12.sp, fontWeight = FontWeight.Medium))
                drawText(text, topLeft = Offset(at.x + 12.dp.toPx(), at.y - text.size.height / 2f))
            }
            MarkerStyle.NONE -> Unit
        }
    }
}

/** A teardrop whose tip is on [tip]: filled (certain) or an outline (less so). */
internal fun DrawScope.drawPin(tip: Offset, color: Color, on: Color, hollow: Boolean) {
    val r = 11.dp.toPx()
    val cy = tip.y - 2.6f * r
    val path = Path().apply {
        moveTo(tip.x, tip.y)
        cubicTo(tip.x - r * 0.6f, tip.y - r * 1.1f, tip.x - r, cy + r * 0.6f, tip.x - r, cy)
        arcTo(androidx.compose.ui.geometry.Rect(tip.x - r, cy - r, tip.x + r, cy + r), 180f, 180f, false)
        cubicTo(tip.x + r, cy + r * 0.6f, tip.x + r * 0.6f, tip.y - r * 1.1f, tip.x, tip.y)
        close()
    }
    if (hollow) {
        drawPath(path, on.copy(alpha = 0.85f))
        drawPath(path, color, style = Stroke(3.dp.toPx()))
    } else {
        drawPath(path, color)
        drawPath(path, on, style = Stroke(2.dp.toPx()))
        drawCircle(on, r * 0.38f, Offset(tip.x, cy))
    }
}

/** 04 §3.3 rule 3's "approx." marker. */
internal fun DrawScope.drawDiamond(at: Offset, color: Color, on: Color) {
    val s = 8.dp.toPx()
    val path = Path().apply {
        moveTo(at.x, at.y - s); lineTo(at.x + s, at.y); lineTo(at.x, at.y + s); lineTo(at.x - s, at.y); close()
    }
    drawPath(path, color)
    drawPath(path, on, style = Stroke(2.dp.toPx()))
}
