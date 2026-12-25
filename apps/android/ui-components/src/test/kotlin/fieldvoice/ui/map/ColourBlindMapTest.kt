package fieldvoice.ui.map

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.core.map.MapMarker
import fieldvoice.core.map.OfflineStyle
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.test.assertTrue

/**
 * T8.4 (APP-FLT-1: "screenshot test in the colour-blind palettes"): the map's markers, seen through protanopia,
 * deuteranopia, tritanopia and no colour at all, stay apart from each other (by shape) and from the basemap
 * (by their outline). The goldens are the simulated images, for a person to look at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ColourBlindMapTest {
    @get:Rule val compose = createComposeRule()

    private val themes = listOf(FieldVoiceContrast.LIGHT, FieldVoiceContrast.DARK, FieldVoiceContrast.HIGH)

    private fun palette(c: FieldVoiceContrast) = if (c == FieldVoiceContrast.DARK) OfflineStyle.DARK else OfflineStyle.LIGHT

    /** Every colour a marker can sit on. */
    private fun grounds(c: FieldVoiceContrast) = palette(c).let { p ->
        listOf(p.background, p.earth, p.green, p.water, p.road, p.majorRoad, p.highway, p.building, p.boundary)
    }.map { android.graphics.Color.parseColor(it) }

    private fun iconsByTheme(): Map<FieldVoiceContrast, MarkerIcons> {
        val got = HashMap<FieldVoiceContrast, MarkerIcons>()
        compose.setContent { themes.forEach { c -> FieldVoiceTheme(c) { got[c] = rememberMarkerIcons() } } }
        compose.waitForIdle()
        return got
    }

    @Test fun `every marker's outline stands off every basemap colour at 3 to 1, in every vision`() {
        val bad = mutableListOf<String>()
        iconsByTheme().forEach { (theme, icons) ->
            for (v in ColourVision.entries) {
                val outline = v.simulate(icons.outline.toArgb())
                grounds(theme).forEach { g ->
                    val ratio = ColourVision.contrast(outline, v.simulate(g))
                    if (ratio < 3f) bad += "$theme $v ground #%06x: %.2f".format(g and 0xffffff, ratio)
                }
            }
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    @Test fun `every pair of markers differs in shape, whatever the colours, in every vision`() {
        val bad = mutableListOf<String>()
        iconsByTheme().forEach { (theme, icons) ->
            val earth = android.graphics.Color.parseColor(palette(theme).earth)
            val shapes = MarkerShape.entries.associateWith { icons.bitmap(it) }
            for (v in ColourVision.entries) {
                val seen = shapes.mapValues { (_, b) -> luminanceOver(v.simulate(b), v.simulate(earth)) }
                for ((i, a) in MarkerShape.entries.withIndex()) for (b in MarkerShape.entries.drop(i + 1)) {
                    val differ = differing(seen.getValue(a), seen.getValue(b))
                    if (differ < 0.08f) bad += "$theme $v $a/$b: %.3f of pixels differ".format(differ)
                }
            }
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** Each pixel's luminance, composited over [ground]: what is left when colour can't be told apart. */
    private fun luminanceOver(b: Bitmap, ground: Int): FloatArray {
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val lg = ColourVision.luminance(ground)
        return FloatArray(px.size) { i ->
            val a = (px[i] ushr 24) / 255f
            a * ColourVision.luminance(px[i] or 0xff000000.toInt()) + (1 - a) * lg
        }
    }

    /** The share of pixels whose luminance differs by more than a tenth. */
    private fun differing(a: FloatArray, b: FloatArray): Float = a.indices.count { abs(a[it] - b[it]) > 0.1f } / a.size.toFloat()

    /** The five markers on the land colour, light then dark, as the map draws them. */
    @Test fun `marker sheets`() {
        compose.setContent {
            Column {
                listOf(FieldVoiceContrast.LIGHT, FieldVoiceContrast.DARK).forEach { c ->
                    FieldVoiceTheme(c) {
                        val icons = rememberMarkerIcons()
                        val ground = Color(android.graphics.Color.parseColor(palette(c).earth))
                        Row(
                            Modifier.background(ground).padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MarkerShape.entries.forEach { s ->
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Image(icons.bitmap(s).asImageBitmap(), null, Modifier.size(26.dp))
                                    Text(s.name.lowercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
            }
        }
        val shot = compose.onRoot().captureToImage().asAndroidBitmap()
        for (v in ColourVision.entries) v.simulate(shot).captureRoboImage("src/test/screenshots/map_markers_${v.name.lowercase()}.png")
    }

    /** The map screen with a pin dropped, in the light theme, through each deficiency. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `map screen`() {
        val ui = TerritoryFixtures.READY.copy(
            syncedUtcMs = null,
            markers = TerritoryFixtures.READY.markers.copy(pin = MapMarker("pin", 40.0, -105.0, OfflineStyle.ICON_PIN)),
        )
        compose.setContent {
            FieldVoiceTheme(FieldVoiceContrast.LIGHT) {
                CompositionLocalProvider(LocalDrawBasemapTiles provides false) {
                    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                        TerritoryMapScreen(ui, onBack = {}, onRefresh = {}, onLongPress = { _, _ -> })
                    }
                }
            }
        }
        val shot = compose.onRoot().captureToImage().asAndroidBitmap()
        listOf(ColourVision.PROTANOPIA, ColourVision.DEUTERANOPIA, ColourVision.TRITANOPIA).forEach { v ->
            v.simulate(shot).captureRoboImage("src/test/screenshots/territory_map_${v.name.lowercase()}.png")
        }
    }
}
