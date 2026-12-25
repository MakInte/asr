package fieldvoice.ui.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SdCardAlert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.core.map.Bounds
import fieldvoice.core.map.MapMarker
import fieldvoice.core.voice.VoiceGrammar
import fieldvoice.ui.review.distanceText
import fieldvoice.core.map.OfflineStyle
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.R
import fieldvoice.ui.components.ScreenHeader
import java.text.DateFormat
import java.util.Date

/** Where the offline map stands, as the screen tells the scouter. */
enum class MapAvailability {
    /** On the phone (an update may still wait for Wi-Fi). */
    READY,
    /** Never synced yet. */
    NOT_SYNCED,
    /** The download waits for Wi-Fi. */
    WIFI,
    /** The server has no basemap installed. */
    NO_BASEMAP,
    /** The basemap is larger than the phone keeps. */
    TOO_BIG,
    /** Not enough free storage. */
    NO_SPACE,
}

/** Everything the map screen shows; the app builds it from the offline map, the fault cache and the location. */
data class TerritoryMapUi(
    val style: String?,
    val bounds: Bounds?,
    val availability: MapAvailability,
    val syncedUtcMs: Long?,
    val assetCount: Int,
    val assetsComplete: Boolean,
    val zoneNames: List<String>,
    val attribution: String?,
    val markers: TerritoryMarkers,
    /** Where the camera goes: an asset the search found (T8.5); null leaves it where the scouter put it. */
    val focus: MapMarker? = null,
)

/** An asset the map search found (Rscribe T8.5); [distanceM] null without a position. */
data class AssetHit(val id: String, val type: String, val lat: Double, val lon: Double, val distanceM: Double?)

/**
 * The map's asset search (Rscribe T8.5): "pole 4417" as written or said. [results] null before a search, empty
 * when nothing on the phone's map matched it.
 */
data class AssetSearchUi(
    val results: List<AssetHit>?,
    val onSearch: (String) -> Unit,
    val onPick: (AssetHit) -> Unit,
)

object TerritoryMapTags {
    const val MAP = "territory_map"
    const val STATUS = "territory_map_status"
    const val ZONES = "territory_map_zones"
    const val REFRESH = "territory_map_refresh"
    const val PIN_HINT = "territory_map_pin_hint"
    const val SEARCH = "territory_map_search"
    const val SEARCH_GO = "territory_map_search_go"
    const val SEARCH_NONE = "territory_map_search_none"
}

/**
 * The offline territory map screen (Rscribe T8.3 = T6.39, T6.24 on the phone): the basemap, assets, faults, crew
 * alerts and the crew's patrol zones, all from the phone, so it works with no signal. Above the map, a line
 * on how current it is (or why it isn't there yet); below, the legend and the crew's zones.
 *
 * T8.4: with [onLongPress], pressing and holding the map drops a pin there (the app puts it in `ui.markers.pin`),
 * and [pinPanel] (what to report at the pin) shows under the map until the app clears it.
 *
 * T8.5: with [assetSearch], a field above the map finds a register asset by its id ("pole 4417"); picking one
 * moves the map to it (the app sets `ui.focus`).
 */
@Composable
fun TerritoryMapScreen(
    ui: TerritoryMapUi,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    onLongPress: ((lat: Double, lon: Double) -> Unit)? = null,
    pinPanel: (@Composable () -> Unit)? = null,
    assetSearch: AssetSearchUi? = null,
) {
    Column(modifier.fillMaxSize().padding(FieldSpacing.page), verticalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
        ScreenHeader(
            stringResource(R.string.map_title),
            onBack = onBack,
            backLabel = stringResource(R.string.map_back),
        ) {
            OutlinedButton(
                onClick = onRefresh,
                modifier = Modifier.heightIn(min = 56.dp).testTag(TerritoryMapTags.REFRESH),
                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            ) {
                Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(FieldSpacing.xs))
                Text(stringResource(R.string.map_refresh))
            }
        }
        Status(ui, Modifier.testTag(TerritoryMapTags.STATUS))
        val style = ui.style
        if (style != null && assetSearch != null) AssetSearch(assetSearch)
        if (style != null) {
            val open = ui.markers.faults.count { it.icon == OfflineStyle.ICON_FAULT_OPEN }
            TerritoryMap(
                style, ui.bounds, ui.markers,
                description = stringResource(R.string.map_description, open, ui.markers.faults.size - open, ui.markers.alerts.size),
                modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(12.dp)).testTag(TerritoryMapTags.MAP),
                onLongPress = onLongPress,
                pinActionLabel = stringResource(R.string.map_pin_action),
                focus = ui.focus,
            )
            if (pinPanel != null) {
                pinPanel()
            } else if (onLongPress != null) {
                Text(
                    stringResource(R.string.map_pin_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(TerritoryMapTags.PIN_HINT),
                )
            }
            Legend(pin = ui.markers.pin != null, me = ui.markers.me != null)
            if (ui.zoneNames.isNotEmpty()) {
                Text(
                    stringResource(R.string.map_zones, ui.zoneNames.joinToString(", ")),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag(TerritoryMapTags.ZONES),
                )
            }
            ui.attribution?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun Status(ui: TerritoryMapUi, modifier: Modifier) {
    val synced = ui.syncedUtcMs?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it)) }
    when (ui.availability) {
        MapAvailability.READY -> {
            val assets = if (ui.assetsComplete) {
                pluralStringResource(R.plurals.map_assets, ui.assetCount, ui.assetCount)
            } else {
                pluralStringResource(R.plurals.map_assets_partial, ui.assetCount, ui.assetCount)
            }
            FieldBanner(
                stringResource(R.string.map_ready),
                modifier,
                body = listOfNotNull(synced?.let { stringResource(R.string.map_updated, it) }, assets).joinToString(" · "),
                icon = Icons.Outlined.Map,
                tone = BannerTone.Info,
            )
        }
        MapAvailability.NOT_SYNCED -> FieldBanner(stringResource(R.string.map_not_synced), modifier,
            body = stringResource(R.string.map_not_synced_body), icon = Icons.Outlined.CloudOff, tone = BannerTone.Attention)
        MapAvailability.WIFI -> FieldBanner(stringResource(R.string.map_wifi), modifier,
            body = stringResource(R.string.map_wifi_body), icon = Icons.Outlined.Wifi, tone = BannerTone.Attention)
        MapAvailability.NO_BASEMAP -> FieldBanner(stringResource(R.string.map_no_basemap), modifier,
            body = stringResource(R.string.map_no_basemap_body), icon = Icons.Outlined.CloudOff, tone = BannerTone.Attention)
        MapAvailability.TOO_BIG -> FieldBanner(stringResource(R.string.map_too_big), modifier,
            body = stringResource(R.string.map_too_big_body), icon = Icons.Outlined.SdCardAlert, tone = BannerTone.Attention)
        MapAvailability.NO_SPACE -> FieldBanner(stringResource(R.string.map_no_space), modifier,
            body = stringResource(R.string.map_no_space_body), icon = Icons.Outlined.SdCardAlert, tone = BannerTone.Attention)
    }
}

@Composable
private fun AssetSearch(search: AssetSearchUi) {
    var query by rememberSaveable { mutableStateOf("") }
    val go = { if (query.isNotBlank()) search.onSearch(query.trim()) }
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.map_search_label)) },
                placeholder = { Text(stringResource(R.string.map_search_example)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { go() }),
                modifier = Modifier.weight(1f).testTag(TerritoryMapTags.SEARCH),
            )
            OutlinedButton(onClick = go, modifier = Modifier.heightIn(min = 56.dp).testTag(TerritoryMapTags.SEARCH_GO)) {
                Icon(Icons.Outlined.Search, null, Modifier.size(18.dp))
                Spacer(Modifier.width(FieldSpacing.xs))
                Text(stringResource(R.string.map_search_go))
            }
        }
        val results = search.results ?: return@Column
        if (results.isEmpty()) {
            Text(
                stringResource(R.string.map_search_none),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag(TerritoryMapTags.SEARCH_NONE),
            )
        }
        results.forEach { a ->
            val name = VoiceGrammar.assetWord(a.type).replaceFirstChar { it.uppercase() } + " " + a.id
            val far = a.distanceM?.let { distanceText(it) }
            TextButton(onClick = { search.onPick(a) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(listOfNotNull(name, far).joinToString(" · "))
            }
        }
    }
}

/** The map's own marker images, so the key matches the map exactly; the pin only while one is dropped. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend(pin: Boolean, me: Boolean) {
    val icons = rememberMarkerIcons()
    // The zone's colour on the map, from the style's palette.
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val zone = Color(android.graphics.Color.parseColor(if (dark) OfflineStyle.DARK.zone else OfflineStyle.LIGHT.zone))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.lg), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
        Key(stringResource(R.string.map_key_open), icons, MarkerShape.TRIANGLE)
        Key(stringResource(R.string.map_key_fixed), icons, MarkerShape.CIRCLE)
        Key(stringResource(R.string.map_key_alert), icons, MarkerShape.SQUARE)
        if (me) Key(stringResource(R.string.map_key_me), icons, MarkerShape.ME)
        if (pin) Key(stringResource(R.string.map_key_pin), icons, MarkerShape.PIN)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(20.dp)) {
                drawRect(zone, style = Stroke(4f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 5f))))
                drawRect(zone.copy(alpha = 0.12f))
            }
            Spacer(Modifier.width(FieldSpacing.xs))
            Text(stringResource(R.string.map_key_zone), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun Key(label: String, icons: MarkerIcons, shape: MarkerShape) {
    val image = remember(icons, shape) { icons.bitmap(shape).asImageBitmap() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(image, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(FieldSpacing.xs))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}
