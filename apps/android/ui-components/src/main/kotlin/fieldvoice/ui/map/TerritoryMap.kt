package fieldvoice.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import fieldvoice.core.map.Bounds
import fieldvoice.core.map.MapFeatures
import fieldvoice.core.map.MapMarker
import fieldvoice.core.map.OfflineStyle
import fieldvoice.ui.theme.FieldVoice
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource

/** What the app draws over the offline map: faults (open or fixed), crew alerts, and the scouter. */
data class TerritoryMarkers(
    val faults: List<MapMarker> = emptyList(),
    val alerts: List<MapMarker> = emptyList(),
    val me: MapMarker? = null,
)

/**
 * The offline territory map (T8.3): MapLibre Native reading [styleJson] (an [OfflineStyle.territory] style, all
 * local files), with gestures, kept inside [bounds]. Open faults are red triangles, fixed ones green circles,
 * crew alerts amber squares: shape tells them apart without colour (the same marks as the fault plot).
 * [description] is what a screen reader says for the map.
 *
 * Under Robolectric ([LocalDrawBasemapTiles] false) MapLibre can't run: a plain box stands in.
 */
@Composable
fun TerritoryMap(
    styleJson: String,
    bounds: Bounds?,
    markers: TerritoryMarkers,
    description: String,
    modifier: Modifier = Modifier,
) {
    if (!LocalDrawBasemapTiles.current) {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).semantics { contentDescription = description })
        return
    }
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val icons = MarkerIcons(
        open = MaterialTheme.colorScheme.error, fixed = FieldVoice.colors.success,
        alert = FieldVoice.colors.warning, edge = MaterialTheme.colorScheme.surface, density = density,
    )
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    val view = remember {
        MapLibre.getInstance(context)
        MapView(context).also { mv ->
            mv.onCreate(null)
            mv.getMapAsync { m ->
                m.uiSettings.isAttributionEnabled = true
                m.uiSettings.isLogoEnabled = false
                m.uiSettings.isRotateGesturesEnabled = false
                m.uiSettings.isTiltGesturesEnabled = false
                map = m
            }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, view) {
        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            view.onPause()
            view.onStop()
            view.onDestroy()
        }
    }
    // A new style (another palette, new assets or zones): load it, with the marker icons, then place the camera.
    LaunchedEffect(map, styleJson, icons) {
        val m = map ?: return@LaunchedEffect
        style = null
        m.setStyle(Style.Builder().fromJson(styleJson)) { s ->
            icons.addTo(s)
            style = s
        }
        bounds?.let { b ->
            val box = LatLngBounds.from(b.maxLat, b.maxLon, b.minLat, b.minLon)
            m.setLatLngBoundsForCameraTarget(box)
            if (m.cameraPosition.zoom < 1.0) {
                val center = markers.me ?: MapMarker("", b.centerLat, b.centerLon)
                m.cameraPosition = CameraPosition.Builder().target(LatLng(center.lat, center.lon)).zoom(if (markers.me != null) 15.0 else 11.0).build()
            }
        }
    }
    LaunchedEffect(style, markers) {
        val s = style ?: return@LaunchedEffect
        s.getSourceAs<GeoJsonSource>(OfflineStyle.SOURCE_FAULTS)?.setGeoJson(MapFeatures.points(markers.faults))
        s.getSourceAs<GeoJsonSource>(OfflineStyle.SOURCE_ALERTS)?.setGeoJson(MapFeatures.points(markers.alerts))
        s.getSourceAs<GeoJsonSource>(OfflineStyle.SOURCE_ME)?.setGeoJson(MapFeatures.points(listOfNotNull(markers.me)))
    }
    AndroidView(factory = { view }, modifier = modifier.semantics { contentDescription = description })
}

/** The marker images, drawn here so the style needs no sprite file. */
private data class MarkerIcons(val open: Color, val fixed: Color, val alert: Color, val edge: Color, val density: Float) {
    fun addTo(style: Style) {
        style.addImage(OfflineStyle.ICON_FAULT_OPEN, draw(Shape.TRIANGLE, open))
        style.addImage(OfflineStyle.ICON_FAULT_FIXED, draw(Shape.CIRCLE, fixed))
        style.addImage(OfflineStyle.ICON_ALERT, draw(Shape.SQUARE, alert))
    }

    private enum class Shape { TRIANGLE, CIRCLE, SQUARE }

    private fun draw(shape: Shape, color: Color): Bitmap {
        val px = (26 * density).toInt()
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val stroke = 2.5f * density
        val inset = stroke
        val path = Path()
        when (shape) {
            Shape.TRIANGLE -> path.apply {
                moveTo(px / 2f, inset); lineTo(px - inset, px - inset); lineTo(inset, px - inset); close()
            }
            Shape.CIRCLE -> path.addCircle(px / 2f, px / 2f, px / 2f - inset, Path.Direction.CW)
            Shape.SQUARE -> path.addRect(inset + 2 * density, inset + 2 * density, px - inset - 2 * density, px - inset - 2 * density, Path.Direction.CW)
        }
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color.toArgb(); style = Paint.Style.FILL })
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = edge.toArgb(); style = Paint.Style.STROKE; strokeWidth = stroke; strokeJoin = Paint.Join.ROUND
        })
        return bmp
    }
}
