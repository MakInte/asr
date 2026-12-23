package fieldvoice.ui.map

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

/**
 * The MapLibre style the review maps draw on (07: self-hosted vector tiles, no API key): a style URL, or a
 * style JSON document (the offline map's, T8.3, which reads the basemap from a file on the phone). Null, the
 * default, draws no basemap: the geometry and the worker's track on a plain background.
 */
val LocalMapStyleUrl = compositionLocalOf<String?> { null }

/**
 * Whether a style URL draws its tiles. Only tests turn it off, to render a review screen "with a
 * basemap" under Robolectric, where MapLibre's native view can't run.
 */
internal val LocalDrawBasemapTiles = compositionLocalOf { true }

/**
 * A MapLibre Native map that only shows tiles: no gestures, the camera set from [projection] (the same
 * Web Mercator, 512 dp tiles), so [GeometryMap]'s drawing lines up with it. The geometry stays in
 * Compose: one renderer for every case, testable without a GPU.
 */
@Composable
internal fun Basemap(styleUrl: String, projection: MapProjection, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val view = remember {
        MapLibre.getInstance(context)
        MapView(context).also { mv ->
            mv.onCreate(null)
            mv.getMapAsync { map ->
                map.uiSettings.setAllGesturesEnabled(false)
                map.uiSettings.isAttributionEnabled = true
                map.uiSettings.isLogoEnabled = false
                map.uiSettings.isCompassEnabled = false
                map.setStyle(if (styleUrl.trimStart().startsWith("{")) Style.Builder().fromJson(styleUrl) else Style.Builder().fromUri(styleUrl))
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
    AndroidView(factory = { view }, modifier = modifier, update = { mv ->
        mv.getMapAsync { map ->
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(projection.center.lat, projection.center.lon)).zoom(projection.zoom).build()
        }
    })
}
