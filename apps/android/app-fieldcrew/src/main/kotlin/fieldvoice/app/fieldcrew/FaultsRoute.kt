package fieldvoice.app.fieldcrew

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddLocationAlt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Flood
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RemoveRoad
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.core.faults.FaultGeo
import fieldvoice.core.faults.Position
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.api.CrewAlertType
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.sync.crewalerts.ClearOutcome
import fieldvoice.sync.crewalerts.CrewAlertRepository
import fieldvoice.sync.crewalerts.NearbyAlerts
import fieldvoice.sync.crewalerts.ReportOutcome
import fieldvoice.sync.faults.FaultCatalog
import fieldvoice.sync.faults.FileOutcome
import fieldvoice.sync.faults.HazardKind
import fieldvoice.sync.faults.MoveOutcome
import fieldvoice.sync.faults.NearbyFaults
import fieldvoice.sync.photos.PhotoKind
import fieldvoice.sync.photos.PhotoSend
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.components.SectionHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.photo.Mark
import fieldvoice.ui.photo.MarkPainter
import fieldvoice.ui.photo.PhotoMarkup
import fieldvoice.ui.theme.FieldVoice
import fieldvoice.ui.theme.MonoSmall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Faults near the worker (plan 14 T6.12, T6.13, T6.37): a plot of the faults around them (no base map: tiles
 * would need a server outside the utility), "Report a fault here" with its type picker and duplicate check,
 * and the list nearest first with each fault's moves. Works offline from the last list the phone saw.
 * Open faults are triangles, fixed ones circles: told apart by shape as well as colour (15 APP-FLT-1).
 * Alerts from other crews (T6.15) sit alongside: "Road blocked here" and "Flooding here", the active ones
 * nearby as squares on the plot and cards with "Clear". The screen refreshes when the server says faults or
 * alerts changed. The crew's own work orders and their ETR (T6.19) come first, in [CrewWorkOrdersSection].
 */
@Composable
fun FaultsRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    BackHandler { go(Route.Home) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var here by remember { mutableStateOf<Position?>(null) }
    var nearby by remember { mutableStateOf<NearbyFaults?>(null) }
    var alerts by remember { mutableStateOf<NearbyAlerts?>(null) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<Int?>(null) }
    var picking by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<Pair<HazardKind, List<HazardFlag>>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    // T6.10: the fault and kind the camera is open for, and the one waiting on the camera permission.
    var camera by remember { mutableStateOf<PhotoFor?>(null) }
    var askingCamera by remember { mutableStateOf<PhotoFor?>(null) }
    // T6.11: the photo just taken, waiting for marks (or none) before it is kept.
    var marking by remember { mutableStateOf<Pair<PhotoFor, TakenPhoto>?>(null) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) camera = askingCamera else message = R.string.photo_camera_denied
        askingCamera = null
    }

    LaunchedEffect(reload) {
        loading = true
        here = CaptureSdk.currentPosition(context) ?: here
        nearby = here?.let { p -> CaptureSdk.faults?.nearby(p.lat, p.lon) }
        alerts = here?.let { p -> CaptureSdk.crewAlerts?.nearby(p.lat, p.lon) }
        loading = false
    }

    // Another crew filed a fault or an alert, or the stream reconnected: show it without a tap on Refresh.
    LaunchedEffect(Unit) {
        CaptureSdk.serverChanges.filter { it == "hazard_flag" || it == "crew_alert" || it == CaptureSdk.RESYNC }.collect { reload++ }
    }

    fun warn(type: CrewAlertType) = scope.launch {
        val p = here ?: return@launch run { message = R.string.faults_no_location }
        message = when (CaptureSdk.crewAlerts?.report(type, p.lat, p.lon)) {
            is ReportOutcome.Reported -> R.string.crew_alerts_sent
            is ReportOutcome.Failed, null -> R.string.crew_alerts_needs_connection
        }
        reload++
    }

    fun clear(alert: CrewAlert) = scope.launch {
        message = when (CaptureSdk.crewAlerts?.clear(alert)) {
            is ClearOutcome.Cleared -> R.string.crew_alerts_cleared
            is ClearOutcome.Gone -> R.string.crew_alerts_gone
            is ClearOutcome.Failed, null -> R.string.crew_alerts_needs_connection
        }
        reload++
    }

    fun file(kind: HazardKind, confirmNew: Boolean) = scope.launch {
        val p = here ?: return@launch run { message = R.string.faults_no_location }
        when (val r = CaptureSdk.faults?.file(kind.code, kind.severity, p.lat, p.lon, confirmNew = confirmNew)) {
            is FileOutcome.Filed -> { message = R.string.faults_filed; selected = r.flag.id; reload++ }
            is FileOutcome.PossibleDuplicate -> asking = kind to r.existing
            is FileOutcome.Failed, null -> message = R.string.faults_needs_connection
        }
    }

    fun openCamera(req: PhotoFor) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            camera = req
        } else {
            askingCamera = req
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    /** [afterPhoto]: this move follows an after photo just sent, so a second refusal doesn't reopen the camera. */
    fun move(flag: HazardFlag, to: FaultStatus, afterPhoto: Boolean = false) = scope.launch {
        val r = CaptureSdk.faults?.move(flag, to, here?.lat, here?.lon)
        // Mark fixed needs an after photo (APP-PHO-4, org setting after_photo_required): take it now.
        if (r is MoveOutcome.Refused && r.code == "after_photo_required" && !afterPhoto) {
            message = R.string.photo_after_needed
            openCamera(PhotoFor(flag, PhotoKind.AFTER))
            return@launch
        }
        message = when (r) {
            is MoveOutcome.Moved -> R.string.faults_moved
            is MoveOutcome.Changed -> R.string.faults_changed
            is MoveOutcome.Refused -> refusal(r.code)
            is MoveOutcome.Failed, null -> R.string.faults_needs_connection
        }
        reload++
    }

    // The photo is sealed and queued first, so it is never lost; then sent now if there is signal.
    // Marks (T6.11) go as a separate transparent layer queued after the photo; the photo itself is kept as taken.
    fun usePhoto(req: PhotoFor, shot: TakenPhoto, marks: List<Mark>) = scope.launch {
        camera = null
        marking = null
        message = R.string.photo_saving
        val saved = CaptureSdk.savePhoto(context, req.flag.id, req.kind, shot.jpeg, shot.takenAtUtcMs)
        if (saved !is CaptureSdk.PhotoSaved.Queued) {
            message = if (saved == CaptureSdk.PhotoSaved.NoLocation) R.string.photo_no_location else R.string.photo_failed
            return@launch
        }
        if (marks.isNotEmpty()) {
            val png = withContext(Dispatchers.Default) { MarkPainter.layer(shot.preview.width, shot.preview.height, marks) }
            CaptureSdk.saveDrawing(saved.id, png)
        }
        val after = req.kind == PhotoKind.AFTER
        when (val sent = CaptureSdk.sendPhoto(saved.id)) {
            PhotoSend.Sent -> if (after) move(req.flag, FaultStatus.REMEDIATED, afterPhoto = true) else message = R.string.photo_sent
            is PhotoSend.Refused -> message = photoRefusal(sent.code)
            is PhotoSend.Retry, PhotoSend.WaitForSignIn -> message = if (after) R.string.photo_saved_mark_later else R.string.photo_saved_offline
        }
    }

    marking?.let { (req, shot) ->
        BackHandler { marking = null; camera = req }
        val image = remember(shot) { shot.preview.asImageBitmap() }
        PhotoMarkup(
            photo = image,
            onDone = { usePhoto(req, shot, it) },
            onSkip = { usePhoto(req, shot, emptyList()) },
            modifier = modifier,
        )
        return
    }

    camera?.let { req ->
        PhotoCapture(
            title = stringResource(if (req.kind == PhotoKind.AFTER) R.string.photo_title_after else R.string.photo_title_before),
            hint = stringResource(R.string.photo_hint, FaultCatalog.label(req.flag.hazardType)),
            onUse = { marking = req to it; camera = null },
            onCancel = { camera = null },
            modifier = modifier,
        )
        return
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(FieldSpacing.page),
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg),
    ) {
        ScreenHeader(
            stringResource(R.string.faults_title),
            onBack = { go(Route.Home) },
            backLabel = stringResource(R.string.gate_back),
        ) {
            OutlinedButton(
                onClick = { reload++ },
                modifier = Modifier.heightIn(min = 56.dp),
                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            ) {
                Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(FieldSpacing.xs))
                Text(stringResource(R.string.faults_refresh))
            }
        }
        val list = nearby
        val (statusIcon, statusText) = when {
            loading -> Icons.Outlined.MyLocation to stringResource(R.string.faults_loading)
            here == null -> Icons.Outlined.LocationOff to stringResource(R.string.faults_no_location)
            list == null -> Icons.Outlined.CloudOff to stringResource(R.string.faults_unavailable)
            !list.fresh && list.fetchedUtcMs != null -> Icons.Outlined.CloudOff to
                stringResource(R.string.faults_offline, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(list.fetchedUtcMs!!)))
            !list.fresh -> Icons.Outlined.CloudOff to stringResource(R.string.faults_offline_none)
            else -> Icons.Outlined.MyLocation to stringResource(R.string.faults_count, list.faults.size)
        }
        StatusStrip(statusIcon, statusText)
        message?.let { FieldBanner(stringResource(it), icon = Icons.Outlined.Info, tone = BannerTone.Info) }

        CrewWorkOrdersSection(onMessage = { message = it })

        val crew = alerts?.alerts.orEmpty()
        if (list != null && here != null) FaultPlot(here!!, list.faults, crew, selected)

        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Button(
                onClick = { picking = !picking; asking = null },
                enabled = here != null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
            ) {
                Icon(Icons.Outlined.AddLocationAlt, null, Modifier.size(20.dp))
                Spacer(Modifier.width(FieldSpacing.sm))
                Text(stringResource(R.string.faults_report_here), style = MaterialTheme.typography.titleMedium)
            }
            Text(
                stringResource(R.string.faults_report_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
            if (picking) TypePicker(onPick = { k -> picking = false; file(k, confirmNew = false) }, onCancel = { picking = false })
            asking?.let { (kind, existing) ->
                // T6.37: "Add to the existing report?" Yes opens the one already filed; no files a new fault.
                DuplicateCheck(
                    kind, existing,
                    onSame = { asking = null; selected = existing.firstOrNull()?.id; message = R.string.faults_showing_existing; reload++ },
                    onNew = { asking = null; file(kind, confirmNew = true) },
                )
            }
        }

        WarnCrews(enabled = here != null, onWarn = ::warn)
        if (here != null && crew.isNotEmpty()) {
            SectionHeader(stringResource(R.string.crew_alerts_section))
            crew.forEach { a -> CrewAlertCard(here!!, a, mine = CaptureSdk.crewAlerts?.reportedHere(a.id) == true, onClear = { clear(a) }) }
        }

        if (list != null && here != null && list.faults.isNotEmpty()) {
            SectionHeader(stringResource(R.string.faults_nearest_first))
            list.faults.forEach { f ->
                FaultCard(
                    here!!, f, f.id == selected, onSelect = { selected = f.id }, onMove = { to -> move(f, to) },
                    onPhoto = { openCamera(PhotoFor(f, PhotoKind.BEFORE)) },
                )
            }
        }
    }
}

/** The fault a photo is for, and whether it shows the fault (before) or the fix (after). */
private data class PhotoFor(val flag: HazardFlag, val kind: PhotoKind)

/** Why the server refused a photo (photos.py), in the worker's words. */
private fun photoRefusal(code: String): Int = when (code) {
    "unknown_flag" -> R.string.photo_refused_gone
    else -> R.string.photo_refused
}

/** Why the server refused a move (faults.py `transition_hazard_flag`), in the worker's words; else the role. */
private fun refusal(code: String?): Int = when (code) {
    "after_photo_required" -> R.string.faults_refused_photo
    "checklist_required" -> R.string.faults_refused_checklist
    "invalid_transition" -> R.string.faults_refused_state
    else -> R.string.faults_refused
}

@Composable
private fun StatusStrip(icon: ImageVector, text: String) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.padding(horizontal = FieldSpacing.md, vertical = FieldSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm),
        ) {
            Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The fault types as large chips, in place of a dialog (one tap, no list to scroll). */
@Composable
internal fun TypePicker(onPick: (HazardKind) -> Unit, onCancel: () -> Unit) {
    FieldCard {
        Text(
            stringResource(R.string.faults_pick_type), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            FaultCatalog.KINDS.forEach { k ->
                OutlinedButton(onClick = { onPick(k) }, modifier = Modifier.heightIn(min = 56.dp)) { Text(k.label) }
            }
        }
        TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 56.dp).align(Alignment.End)) {
            Text(stringResource(R.string.faults_cancel))
        }
    }
}

@Composable
internal fun DuplicateCheck(kind: HazardKind, existing: List<HazardFlag>, onSame: () -> Unit, onNew: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    FieldCard(container = cs.errorContainer, border = false) {
        Text(
            stringResource(R.string.faults_duplicate_title), style = MaterialTheme.typography.titleMedium, color = cs.onErrorContainer,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            stringResource(R.string.faults_duplicate_body, kind.label, FaultGeo.spokenDistance(existing.firstOrNull()?.distanceM ?: 0.0)),
            style = MaterialTheme.typography.bodyMedium, color = cs.onErrorContainer,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            OutlinedButton(
                onClick = onSame, modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                colors = ButtonDefaults.outlinedButtonColors(containerColor = cs.surfaceContainerLowest, contentColor = cs.onSurface),
            ) { Text(stringResource(R.string.faults_duplicate_yes)) }
            Button(
                onClick = onNew, modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
            ) { Text(stringResource(R.string.faults_duplicate_no)) }
        }
    }
}

@Composable
private fun FaultPlot(here: Position, faults: List<HazardFlag>, alerts: List<CrewAlert>, selected: String?) {
    val reach = max(200.0, (faults.map { it.distanceM ?: 0.0 } + alerts.map { it.distanceM ?: 0.0 }).maxOrNull() ?: 0.0) * 1.1
    val open = faults.count { it.status.open }
    val description = stringResource(R.string.faults_plot_description, open, faults.size - open) +
        if (alerts.isEmpty()) "" else " " + stringResource(R.string.crew_alerts_plot_description, alerts.size)
    val alertColor = FieldVoice.colors.warning
    val ring = MaterialTheme.colorScheme.outlineVariant
    val me = MaterialTheme.colorScheme.primary
    val openColor = MaterialTheme.colorScheme.error
    val fixedColor = FieldVoice.colors.success
    FieldCard {
        Box(Modifier.fillMaxWidth().padding(horizontal = FieldSpacing.xl), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxWidth().widthIn(max = 280.dp).aspectRatio(1f).padding(FieldSpacing.lg).semantics { contentDescription = description }) {
                val c = Offset(size.width / 2, size.height / 2)
                val r = size.minDimension / 2
                drawCircle(ring, r, c, style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 12f))))
                drawCircle(ring, r * 2 / 3, c, style = Stroke(2f))
                drawCircle(ring, r / 3, c, style = Stroke(2f))
                drawLine(ring, Offset(c.x, c.y - r), Offset(c.x, c.y + r), 2f)
                drawLine(ring, Offset(c.x - r, c.y), Offset(c.x + r, c.y), 2f)
                drawCircle(me, 28f, c, alpha = 0.4f, style = Stroke(4f))
                drawCircle(me, 14f, c)
                faults.forEach { f ->
                    val (east, north) = FaultGeo.offsetM(here.lat, here.lon, f.lat, f.lon)
                    val at = Offset(c.x + (east / reach * r).toFloat(), c.y - (north / reach * r).toFloat())
                    val s = if (f.id == selected) 26f else 18f
                    if (f.status.open) {
                        val tri = Path().apply {
                            moveTo(at.x, at.y - s); lineTo(at.x + s, at.y + s); lineTo(at.x - s, at.y + s); close()
                        }
                        drawPath(tri, openColor)
                    } else {
                        drawCircle(fixedColor, s, at)
                    }
                }
                // Crew alerts: amber squares, a third shape (T6.15).
                alerts.forEach { a ->
                    val (east, north) = FaultGeo.offsetM(here.lat, here.lon, a.lat, a.lon)
                    val at = Offset(c.x + (east / reach * r).toFloat(), c.y - (north / reach * r).toFloat())
                    drawRect(alertColor, Offset(at.x - 15f, at.y - 15f), androidx.compose.ui.geometry.Size(30f, 30f))
                }
            }
            val label = MaterialTheme.typography.labelMedium
            val tint = MaterialTheme.colorScheme.onSurfaceVariant
            Text(stringResource(R.string.faults_compass_north), Modifier.align(Alignment.TopCenter), style = label, color = tint)
            Text(stringResource(R.string.faults_compass_south), Modifier.align(Alignment.BottomCenter), style = label, color = tint)
            Text(stringResource(R.string.faults_compass_west), Modifier.align(Alignment.CenterStart), style = label, color = tint)
            Text(stringResource(R.string.faults_compass_east), Modifier.align(Alignment.CenterEnd), style = label, color = tint)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
            Text(
                stringResource(R.string.faults_plot_scale, FaultGeo.spokenDistance(reach)),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(stringResource(R.string.faults_open_count, open), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun FaultCard(here: Position, f: HazardFlag, selected: Boolean, onSelect: () -> Unit, onMove: (FaultStatus) -> Unit, onPhoto: () -> Unit) {
    val compass = stringArrayResource(R.array.faults_compass)
    val bearing = FaultGeo.bearingDeg(here.lat, here.lon, f.lat, f.lon)
    val direction = compass[((bearing / 45.0).roundToInt() % 8 + 8) % 8]
    val cs = MaterialTheme.colorScheme
    FieldCard(onClick = onSelect) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            // The plot's shape, so a card and its mark match without colour.
            Icon(
                if (f.status.open) Icons.Outlined.Warning else Icons.Outlined.CheckCircle, null,
                Modifier.size(20.dp).padding(top = 2.dp), tint = if (f.status.open) cs.error else FieldVoice.colors.success,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                Text(
                    stringResource(R.string.faults_distance_direction, FaultGeo.spokenDistance(f.distanceM ?: 0.0), direction),
                    style = MonoSmall, color = cs.primary,
                )
                Text(FaultCatalog.label(f.hazardType), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.faults_severity, f.severity.name.lowercase()),
                    style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                )
            }
            StatusBadge(statusLabel(f.status), statusTone(f.status), dot = false)
        }
        if (f.identifiedByMe) Text(stringResource(R.string.faults_you_reported), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        if (f.resolvedByMe) Text(stringResource(R.string.faults_you_fixed), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        f.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (selected || f.status.open) {
            val moves = FaultCatalog.moves(f)
            // The forward move is the filled button; cancelling and the rest stay outlined.
            val main = moves.firstOrNull { it != FaultStatus.CANCELLED }
            main?.let { Button(onClick = { onMove(it) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(moveLabel(it)) } }
            moves.filter { it != main }.forEach { to ->
                OutlinedButton(
                    onClick = { onMove(to) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    border = BorderStroke(1.dp, cs.outlineVariant),
                ) { Text(moveLabel(to)) }
            }
            if (f.status.open) {
                OutlinedButton(
                    onClick = onPhoto, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    border = BorderStroke(1.dp, cs.outlineVariant),
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(Icons.Outlined.PhotoCamera, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(FieldSpacing.xs))
                    Text(stringResource(R.string.photo_add))
                }
            }
        }
    }
}

private fun statusTone(s: FaultStatus): BadgeTone = when (s) {
    FaultStatus.ASSIGNED, FaultStatus.IN_PROGRESS -> BadgeTone.Attention
    FaultStatus.REMEDIATED, FaultStatus.VERIFIED -> BadgeTone.Success
    FaultStatus.REPORTED, FaultStatus.CANCELLED, FaultStatus.DUPLICATE -> BadgeTone.Neutral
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

/** "Road blocked here" and "Flooding here": one tap each, sent at once (T6.15). */
@Composable
private fun WarnCrews(enabled: Boolean, onWarn: (CrewAlertType) -> Unit) {
    FieldCard {
        Text(
            stringResource(R.string.crew_alerts_warn_title), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        Text(stringResource(R.string.crew_alerts_warn_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            CrewAlertType.entries.forEach { t ->
                OutlinedButton(
                    onClick = { onWarn(t) }, enabled = enabled, modifier = Modifier.heightIn(min = 56.dp),
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(alertIcon(t), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(FieldSpacing.xs))
                    Text(stringResource(if (t == CrewAlertType.ROADBLOCK) R.string.crew_alerts_roadblock_here else R.string.crew_alerts_flooding_here))
                }
            }
        }
    }
}

@Composable
private fun CrewAlertCard(here: Position, a: CrewAlert, mine: Boolean, onClear: () -> Unit) {
    val compass = stringArrayResource(R.array.faults_compass)
    val direction = compass[((FaultGeo.bearingDeg(here.lat, here.lon, a.lat, a.lon) / 45.0).roundToInt() % 8 + 8) % 8]
    val cs = MaterialTheme.colorScheme
    FieldCard {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Icon(alertIcon(a.alertType), null, Modifier.size(20.dp).padding(top = 2.dp), tint = FieldVoice.colors.warning)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                Text(
                    stringResource(R.string.faults_distance_direction, FaultGeo.spokenDistance(a.distanceM ?: 0.0), direction),
                    style = MonoSmall, color = cs.primary,
                )
                Text(
                    stringResource(if (a.alertType == CrewAlertType.ROADBLOCK) R.string.crew_alerts_roadblock else R.string.crew_alerts_flooding),
                    style = MaterialTheme.typography.titleMedium,
                )
                CrewAlertRepository.expiresUtcMs(a)?.let {
                    Text(
                        stringResource(R.string.crew_alerts_until, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it))),
                        style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                    )
                }
            }
        }
        if (mine) Text(stringResource(R.string.crew_alerts_yours), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        a.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        OutlinedButton(
            onClick = onClear, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            border = BorderStroke(1.dp, cs.outlineVariant),
        ) {
            Text(stringResource(if (a.alertType == CrewAlertType.ROADBLOCK) R.string.crew_alerts_clear_road else R.string.crew_alerts_clear_water))
        }
    }
}

private fun alertIcon(t: CrewAlertType): ImageVector = when (t) {
    CrewAlertType.ROADBLOCK -> Icons.Outlined.RemoveRoad
    CrewAlertType.FLOODING -> Icons.Outlined.Flood
}
