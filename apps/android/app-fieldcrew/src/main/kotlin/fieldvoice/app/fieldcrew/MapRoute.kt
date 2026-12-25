package fieldvoice.app.fieldcrew

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.core.faults.Position
import fieldvoice.core.map.MapMarker
import fieldvoice.core.map.OfflineStyle
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.api.CrewAlertStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.sync.faults.FileOutcome
import fieldvoice.sync.faults.HazardKind
import fieldvoice.sync.map.OfflineMap
import fieldvoice.sync.map.Waiting
import fieldvoice.ui.map.AssetHit
import fieldvoice.ui.map.AssetSearchUi
import fieldvoice.ui.map.MapAvailability
import fieldvoice.ui.map.TerritoryMapScreen
import fieldvoice.ui.map.TerritoryMapUi
import fieldvoice.ui.map.TerritoryMarkers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The offline territory map (Rscribe T8.3): the basemap, the org's assets and the crew's patrol zone from the
 * offline map on the phone, with the open faults, crew alerts and the scouter's position on top. Faults and alerts
 * are org work data, so the map sits outside the read gate like the fault screen. With no signal the faults come
 * from the fault cache; Refresh asks the server again and syncs the map (a large download still waits for Wi-Fi).
 *
 * T8.4: press and hold the map to drop a pin, pick what it is, and the fault is filed at the pin rather than where
 * the scouter stands (a downed wire seen across a field). The same duplicate check as the fault screen follows.
 *
 * T8.5: "pole 4417" typed or dictated in the search finds the asset in the phone's register and moves the map to it.
 */
@Composable
fun MapRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    BackHandler { go(Route.Home) }
    val context = LocalContext.current
    val map by remember { CaptureSdk.offlineMap?.current ?: MutableStateFlow(null) }.collectAsState()
    var reload by remember { mutableIntStateOf(0) }
    var here by remember { mutableStateOf<Position?>(null) }
    var faults by remember { mutableStateOf<List<HazardFlag>>(emptyList()) }
    var alerts by remember { mutableStateOf<List<CrewAlert>>(emptyList()) }
    var pin by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var asking by remember { mutableStateOf<Pair<HazardKind, List<HazardFlag>>?>(null) }
    // T8.5: the asset search's results (null before one) and the asset the map moved to.
    var found by remember { mutableStateOf<List<AssetHit>?>(null) }
    var focus by remember { mutableStateOf<MapMarker?>(null) }
    val scope = rememberCoroutineScope()
    fun say(id: Int) = Toast.makeText(context, id, Toast.LENGTH_LONG).show()

    fun file(kind: HazardKind, confirmNew: Boolean) = scope.launch {
        val (lat, lon) = pin ?: return@launch
        when (val r = CaptureSdk.faults?.file(kind.code, kind.severity, lat, lon, confirmNew = confirmNew)) {
            is FileOutcome.Filed -> { pin = null; asking = null; say(R.string.faults_filed); reload++ }
            is FileOutcome.PossibleDuplicate -> asking = kind to r.existing
            is FileOutcome.Failed, null -> say(R.string.faults_needs_connection)
        }
    }

    LaunchedEffect(reload) {
        // The cache first, so the map fills at once with no signal; then the server near the scouter.
        faults = CaptureSdk.faults?.cachedOpen().orEmpty()
        here = CaptureSdk.currentPosition(context) ?: here
        here?.let { p ->
            CaptureSdk.faults?.nearby(p.lat, p.lon)?.let { faults = it.faults }
            CaptureSdk.crewAlerts?.nearby(p.lat, p.lon)?.let { alerts = it.alerts }
        }
    }
    // Another crew filed a fault or an alert, or the stream reconnected.
    LaunchedEffect(Unit) {
        CaptureSdk.serverChanges.filter { it == "hazard_flag" || it == "crew_alert" || it == CaptureSdk.RESYNC }.collect { reload++ }
    }

    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    TerritoryMapScreen(
        ui = territoryMapUi(map, dark, faults, alerts, here, pin).copy(focus = focus),
        onBack = { go(Route.Home) },
        onRefresh = {
            CaptureSdk.syncOfflineMap()
            reload++
        },
        modifier = modifier,
        onLongPress = { lat, lon -> pin = lat to lon; asking = null },
        assetSearch = AssetSearchUi(
            results = found,
            onSearch = { q ->
                scope.launch {
                    val at = here
                    found = withContext(Dispatchers.IO) {
                        CaptureSdk.offlineMap?.findAssets(q, at?.lat, at?.lon).orEmpty()
                            .map { AssetHit(it.id, it.type, it.lat, it.lon, it.distanceM) }
                    }
                }
            },
            onPick = { a -> focus = MapMarker("asset:${a.id}", a.lat, a.lon) },
        ),
        pinPanel = pin?.let {
            {
                val dup = asking
                if (dup != null) {
                    // "Add to the existing report?" Yes drops the pin (the fault is already on the map); no files anew.
                    DuplicateCheck(
                        dup.first, dup.second,
                        onSame = { pin = null; asking = null; say(R.string.faults_showing_existing) },
                        onNew = { asking = null; file(dup.first, confirmNew = true) },
                    )
                } else {
                    TypePicker(onPick = { file(it, confirmNew = false) }, onCancel = { pin = null })
                }
            }
        },
    )
}

/** The screen's state from the offline map and what is on top of it; pure, for the tests. */
internal fun territoryMapUi(
    map: OfflineMap?,
    dark: Boolean,
    faults: List<HazardFlag>,
    alerts: List<CrewAlert>,
    here: Position?,
    pin: Pair<Double, Double>? = null,
): TerritoryMapUi = TerritoryMapUi(
    style = map?.territoryStyle(dark),
    bounds = map?.info?.bounds,
    availability = availability(map),
    syncedUtcMs = map?.syncedUtcMs,
    assetCount = map?.assetCount ?: 0,
    assetsComplete = map?.assetsComplete ?: true,
    zoneNames = map?.zoneNames.orEmpty(),
    attribution = map?.attribution,
    markers = TerritoryMarkers(
        faults = faults.map { f ->
            MapMarker(f.id, f.lat, f.lon, if (f.status.open) OfflineStyle.ICON_FAULT_OPEN else OfflineStyle.ICON_FAULT_FIXED)
        },
        alerts = alerts.filter { it.status == CrewAlertStatus.ACTIVE }.map { MapMarker(it.id, it.lat, it.lon, OfflineStyle.ICON_ALERT) },
        me = here?.let { MapMarker("me", it.lat, it.lon) },
        pin = pin?.let { (lat, lon) -> MapMarker("pin", lat, lon, OfflineStyle.ICON_PIN) },
    ),
)

/** A basemap on the phone is READY even when an update waits; otherwise why it is missing. */
internal fun availability(map: OfflineMap?): MapAvailability = when {
    map == null -> MapAvailability.NOT_SYNCED
    map.basemap != null -> MapAvailability.READY
    else -> when (map.waiting) {
        Waiting.WIFI -> MapAvailability.WIFI
        Waiting.NO_BASEMAP -> MapAvailability.NO_BASEMAP
        Waiting.TOO_BIG -> MapAvailability.TOO_BIG
        Waiting.NO_SPACE -> MapAvailability.NO_SPACE
        null -> if (map.syncedUtcMs == null) MapAvailability.NOT_SYNCED else MapAvailability.NO_BASEMAP
    }
}
