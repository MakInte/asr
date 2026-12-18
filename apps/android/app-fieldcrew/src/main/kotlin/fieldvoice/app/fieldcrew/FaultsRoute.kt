package fieldvoice.app.fieldcrew

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.core.faults.FaultGeo
import fieldvoice.core.faults.Position
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.sync.faults.FaultCatalog
import fieldvoice.sync.faults.FileOutcome
import fieldvoice.sync.faults.HazardKind
import fieldvoice.sync.faults.MoveOutcome
import fieldvoice.sync.faults.NearbyFaults
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.math.max

/** Open faults are red triangles, fixed ones green circles: told apart by shape as well as colour (15 APP-FLT-1). */
private val OPEN_RED = Color(0xFFC62828)
private val FIXED_GREEN = Color(0xFF2E7D32)

/**
 * Faults near the worker (plan 14 T6.12, T6.13, T6.37): a plot of the faults around them (no base map: tiles
 * would need a server outside the utility), the list nearest first with each fault's moves, and "Report a
 * fault here". Works offline from the last list the phone saw.
 */
@Composable
fun FaultsRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    BackHandler { go(Route.Home) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var here by remember { mutableStateOf<Position?>(null) }
    var nearby by remember { mutableStateOf<NearbyFaults?>(null) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<Int?>(null) }
    var picking by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<Pair<HazardKind, List<HazardFlag>>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reload) {
        loading = true
        here = CaptureSdk.currentPosition(context) ?: here
        nearby = here?.let { p -> CaptureSdk.faults?.nearby(p.lat, p.lon) }
        loading = false
    }

    fun file(kind: HazardKind, confirmNew: Boolean) = scope.launch {
        val p = here ?: return@launch run { message = R.string.faults_no_location }
        when (val r = CaptureSdk.faults?.file(kind.code, kind.severity, p.lat, p.lon, confirmNew = confirmNew)) {
            is FileOutcome.Filed -> { message = R.string.faults_filed; selected = r.flag.id; reload++ }
            is FileOutcome.PossibleDuplicate -> asking = kind to r.existing
            is FileOutcome.Failed, null -> message = R.string.faults_needs_connection
        }
    }

    fun move(flag: HazardFlag, to: FaultStatus) = scope.launch {
        message = when (CaptureSdk.faults?.move(flag, to, here?.lat, here?.lon)) {
            is MoveOutcome.Moved -> R.string.faults_moved
            is MoveOutcome.Changed -> R.string.faults_changed
            is MoveOutcome.Refused -> R.string.faults_refused
            is MoveOutcome.Failed, null -> R.string.faults_needs_connection
        }
        reload++
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.faults_title), style = MaterialTheme.typography.headlineSmall)
        val list = nearby
        Text(
            when {
                loading -> stringResource(R.string.faults_loading)
                here == null -> stringResource(R.string.faults_no_location)
                list == null -> stringResource(R.string.faults_unavailable)
                !list.fresh && list.fetchedUtcMs != null ->
                    stringResource(R.string.faults_offline, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(list.fetchedUtcMs!!)))
                !list.fresh -> stringResource(R.string.faults_offline_none)
                else -> stringResource(R.string.faults_count, list.faults.size)
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        message?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        Button(
            onClick = { picking = true },
            enabled = here != null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
        ) { Text(stringResource(R.string.faults_report_here)) }
        if (list != null && here != null) {
            FaultPlot(here!!, list.faults, selected)
            list.faults.forEach { f -> FaultCard(f, f.id == selected, onSelect = { selected = f.id }, onMove = { to -> move(f, to) }) }
        }
        OutlinedButton(onClick = { reload++ }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.faults_refresh))
        }
        OutlinedButton(onClick = { go(Route.Home) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.gate_back))
        }
    }

    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(R.string.faults_pick_type)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FaultCatalog.KINDS.forEach { k ->
                        OutlinedButton(
                            onClick = { picking = false; file(k, confirmNew = false) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        ) { Text(k.label) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { picking = false }) { Text(stringResource(R.string.faults_cancel)) } },
        )
    }

    asking?.let { (kind, existing) ->
        // T6.37: "Add to the existing report?" Yes opens the one already filed; no files a new fault.
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(stringResource(R.string.faults_duplicate_title)) },
            text = {
                Text(stringResource(R.string.faults_duplicate_body, kind.label, FaultGeo.spokenDistance(existing.firstOrNull()?.distanceM ?: 0.0)))
            },
            confirmButton = {
                TextButton(onClick = { asking = null; selected = existing.firstOrNull()?.id; message = R.string.faults_showing_existing; reload++ }) {
                    Text(stringResource(R.string.faults_duplicate_yes))
                }
            },
            dismissButton = {
                TextButton(onClick = { asking = null; file(kind, confirmNew = true) }) { Text(stringResource(R.string.faults_duplicate_no)) }
            },
        )
    }
}

@Composable
private fun FaultPlot(here: Position, faults: List<HazardFlag>, selected: String?) {
    val reach = max(200.0, faults.maxOfOrNull { it.distanceM ?: 0.0 } ?: 0.0) * 1.1
    val description = stringResource(R.string.faults_plot_description, faults.count { it.status.open }, faults.count { !it.status.open })
    val ring = MaterialTheme.colorScheme.outline
    val me = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).semantics { contentDescription = description }) {
        val c = Offset(size.width / 2, size.height / 2)
        val r = size.minDimension / 2
        drawCircle(ring, r, c, style = Stroke(2f))
        drawCircle(ring, r / 2, c, style = Stroke(1f))
        drawCircle(me, 12f, c)
        faults.forEach { f ->
            val (east, north) = FaultGeo.offsetM(here.lat, here.lon, f.lat, f.lon)
            val at = Offset(c.x + (east / reach * r).toFloat(), c.y - (north / reach * r).toFloat())
            val s = if (f.id == selected) 26f else 18f
            if (f.status.open) {
                val tri = Path().apply {
                    moveTo(at.x, at.y - s); lineTo(at.x + s, at.y + s); lineTo(at.x - s, at.y + s); close()
                }
                drawPath(tri, OPEN_RED)
            } else {
                drawCircle(FIXED_GREEN, s, at)
            }
        }
    }
    Text(stringResource(R.string.faults_plot_scale, FaultGeo.spokenDistance(reach)), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun FaultCard(f: HazardFlag, selected: Boolean, onSelect: () -> Unit, onMove: (FaultStatus) -> Unit) {
    Card(onClick = onSelect, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (f.status.open) "▲" else "●", color = if (f.status.open) OPEN_RED else FIXED_GREEN, style = MaterialTheme.typography.titleMedium)
                Text(FaultCatalog.label(f.hazardType), style = MaterialTheme.typography.titleMedium)
            }
            Text(
                stringResource(R.string.faults_card_line, statusLabel(f.status), f.severity.name.lowercase(), FaultGeo.spokenDistance(f.distanceM ?: 0.0)),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (f.identifiedByMe) Text(stringResource(R.string.faults_you_reported), style = MaterialTheme.typography.bodySmall)
            if (f.resolvedByMe) Text(stringResource(R.string.faults_you_fixed), style = MaterialTheme.typography.bodySmall)
            f.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (selected || f.status.open) {
                FaultCatalog.moves(f).forEach { to ->
                    OutlinedButton(onClick = { onMove(to) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                        Text(moveLabel(to))
                    }
                }
            }
        }
    }
}

@Composable
private fun statusLabel(s: FaultStatus): String = stringResource(
    when (s) {
        FaultStatus.REPORTED -> R.string.fault_status_reported
        FaultStatus.ASSIGNED -> R.string.fault_status_assigned
        FaultStatus.IN_PROGRESS -> R.string.fault_status_in_progress
        FaultStatus.REMEDIATED -> R.string.fault_status_remediated
        FaultStatus.VERIFIED -> R.string.fault_status_verified
        FaultStatus.CANCELLED -> R.string.fault_status_cancelled
        FaultStatus.DUPLICATE -> R.string.fault_status_duplicate
    },
)

@Composable
private fun moveLabel(to: FaultStatus): String = stringResource(
    when (to) {
        FaultStatus.IN_PROGRESS -> R.string.fault_move_start
        FaultStatus.REMEDIATED -> R.string.fault_move_fixed
        FaultStatus.CANCELLED -> R.string.fault_move_cancel
        else -> R.string.fault_move_other
    },
)
