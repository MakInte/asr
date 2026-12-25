package fieldvoice.ui.map

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import fieldvoice.core.map.Bounds
import fieldvoice.core.map.MapFeatures
import fieldvoice.core.map.MapMarker
import fieldvoice.core.map.OfflineStyle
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
    /** A pin dropped with a long-press (T8.4), not filed yet. */
    val pin: MapMarker? = null,
)

/**
 * The offline territory map (T8.3): MapLibre Native reading [styleJson] (an [OfflineStyle.territory] style, all
 * local files), with gestures, kept inside [bounds]. Open faults are red triangles, fixed ones green circles,
 * crew alerts amber squares, the scouter a ring ([MarkerShape]): shape tells them apart without colour.
 * [description] is what a screen reader says for the map.
 *
 * [onLongPress] (T8.4): press and hold a spot to drop a pin there. A screen reader can't long-press a map, so the
 * same thing is offered as an accessibility action ([pinActionLabel]) that drops it at the map's centre.
 *
 * [focus] (T8.5): when it changes, the camera flies to it (an asset the search found).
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
    onLongPress: ((lat: Double, lon: Double) -> Unit)? = null,
    pinActionLabel: String? = null,
    focus: MapMarker? = null,
) {
    val longPress by rememberUpdatedState(onLongPress)
    // The centre a screen reader's action pins: the camera's target, or the territory's middle before there is one.
    var centre by remember { mutableStateOf(bounds?.let { LatLng(it.centerLat, it.centerLon) }) }
    val a11y = Modifier.semantics {
        contentDescription = description
        val drop = longPress
        val at = centre
        if (drop != null && pinActionLabel != null && at != null) {
            customActions = listOf(CustomAccessibilityAction(pinActionLabel) { drop(at.latitude, at.longitude); true })
        }
    }
    if (!LocalDrawBasemapTiles.current) {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).then(a11y))
        return
    }
    val context = LocalContext.current
    val icons = rememberMarkerIcons()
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
                m.addOnMapLongClickListener { at ->
                    val drop = longPress ?: return@addOnMapLongClickListener false
                    mv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    drop(at.latitude, at.longitude)
                    true
                }
                m.addOnCameraIdleListener { centre = m.cameraPosition.target ?: centre }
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
    LaunchedEffect(map, focus) {
        val m = map ?: return@LaunchedEffect
        val f = focus ?: return@LaunchedEffect
        m.animateCamera(org.maplibre.android.camera.CameraUpdateFactory.newLatLngZoom(LatLng(f.lat, f.lon), maxOf(m.cameraPosition.zoom, 17.0)))
    }
    LaunchedEffect(style, markers) {
        val s = style ?: return@LaunchedEffect
        s.getSourceAs<GeoJsonSource>(OfflineStyle.SOURCE_FAULTS)?.setGeoJson(MapFeatures.points(markers.faults + listOfNotNull(markers.pin)))
        s.getSourceAs<GeoJsonSource>(OfflineStyle.SOURCE_ALERTS)?.setGeoJson(MapFeatures.points(markers.alerts))
        s.getSourceAs<GeoJsonSource>(OfflineStyle.SOURCE_ME)?.setGeoJson(MapFeatures.points(listOfNotNull(markers.me)))
    }
    AndroidView(factory = { view }, modifier = modifier.then(a11y))
}
