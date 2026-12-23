package fieldvoice.ui.map

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.core.map.Bounds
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
import kotlin.test.assertEquals

internal object TerritoryFixtures {
    val BOX = Bounds(-105.3, 39.9, -104.6, 40.2)
    val READY = TerritoryMapUi(
        style = OfflineStyle.territory("/m/basemap.pmtiles", "© OpenStreetMap", "/m/assets.geojson", "/m/zones.geojson"),
        bounds = BOX,
        availability = MapAvailability.READY,
        syncedUtcMs = 1_766_500_000_000,
        assetCount = 41_210,
        assetsComplete = true,
        zoneNames = listOf("North 3"),
        attribution = "© OpenStreetMap contributors",
        markers = TerritoryMarkers(
            faults = listOf(
                MapMarker("hf_1", 40.0, -105.0, OfflineStyle.ICON_FAULT_OPEN),
                MapMarker("hf_2", 40.01, -105.01, OfflineStyle.ICON_FAULT_OPEN),
                MapMarker("hf_3", 40.02, -105.0, OfflineStyle.ICON_FAULT_FIXED),
            ),
            alerts = listOf(MapMarker("ca_1", 40.0, -105.02, OfflineStyle.ICON_ALERT)),
            me = MapMarker("me", 40.005, -105.005),
        ),
    )
    val WAITING = READY.copy(style = null, bounds = null, availability = MapAvailability.WIFI, syncedUtcMs = null, assetCount = 0)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TerritoryMapScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun show(ui: TerritoryMapUi, onRefresh: () -> Unit = {}) = compose.setContent {
        FieldVoiceTheme(FieldVoiceContrast.LIGHT) {
            CompositionLocalProvider(LocalDrawBasemapTiles provides false) {
                TerritoryMapScreen(ui, onBack = {}, onRefresh = onRefresh)
            }
        }
    }

    @Test fun `a downloaded map shows its age, assets, zone and what is on it`() {
        show(TerritoryFixtures.READY)
        compose.onNodeWithText("Offline map").assertIsDisplayed()
        compose.onNodeWithText("41210 assets", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Your patrol zone: North 3").assertIsDisplayed()
        compose.onNode(hasContentDescription("Map. 2 open faults, 1 fixed, 1 crew alerts.")).assertIsDisplayed()
        compose.onNodeWithText("Open fault").assertIsDisplayed()
        compose.onNodeWithText("© OpenStreetMap contributors").assertIsDisplayed()
    }

    @Test fun `a map that waits for Wi-Fi says so and draws none`() {
        var refreshed = 0
        show(TerritoryFixtures.WAITING) { refreshed++ }
        compose.onNodeWithText("Waiting for Wi-Fi").assertIsDisplayed()
        compose.onNodeWithTag(TerritoryMapTags.MAP).assertDoesNotExist()
        compose.onNodeWithTag(TerritoryMapTags.REFRESH).performClick()
        assertEquals(1, refreshed)
    }

    @Test fun `a register cut short says it shows only the first assets`() {
        show(TerritoryFixtures.READY.copy(assetCount = 400_000, assetsComplete = false))
        compose.onNodeWithText("First 400000 assets only", substring = true).assertIsDisplayed()
    }

    @Test fun `no room for the map says so`() {
        show(TerritoryFixtures.WAITING.copy(availability = MapAvailability.NO_SPACE))
        compose.onNodeWithText("Not enough storage for the map").assertIsDisplayed()
    }

    @Test fun `no basemap on the server says whom to ask`() {
        show(TerritoryFixtures.WAITING.copy(availability = MapAvailability.NO_BASEMAP))
        compose.onNodeWithText("Ask your administrator to install the territory map.").assertIsDisplayed()
    }
}

/** The map screen's frame (the map itself is MapLibre's, which Robolectric can't draw), light and dark. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class TerritoryMapScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private fun shot(ui: TerritoryMapUi, dark: Boolean, name: String) {
        compose.setContent {
            FieldVoiceTheme(if (dark) FieldVoiceContrast.DARK else FieldVoiceContrast.LIGHT) {
                CompositionLocalProvider(LocalDrawBasemapTiles provides false) {
                    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                        TerritoryMapScreen(ui, onBack = {}, onRefresh = {})
                    }
                }
            }
        }
        compose.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }

    // No clock time in a golden: it would follow the machine's time zone.
    private val ready = TerritoryFixtures.READY.copy(syncedUtcMs = null)

    @Test fun `ready, light`() = shot(ready, dark = false, "territory_map_light")

    @Test fun `ready, dark`() = shot(ready, dark = true, "territory_map_dark")

    @Test fun `waiting for Wi-Fi`() = shot(TerritoryFixtures.WAITING, dark = false, "territory_map_wifi")
}
