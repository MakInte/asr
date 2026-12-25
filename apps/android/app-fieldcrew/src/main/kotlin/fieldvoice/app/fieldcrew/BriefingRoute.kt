package fieldvoice.app.fieldcrew

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.core.faults.FaultGeo
import fieldvoice.sync.api.Briefing
import fieldvoice.sync.briefing.BriefingSpeech
import fieldvoice.sync.briefing.DayBriefing
import fieldvoice.sync.faults.FaultCatalog
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.ScreenHeader
import fieldvoice.ui.components.SectionHeader
import fieldvoice.ui.components.StatusBadge
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The pre-job briefing (plan 14 T6.35): the storm, a guest's access end, the crew's work orders, and the open
 * faults, critical loads and crew alerts near that work. The last briefing is kept on the phone, so this opens
 * with no signal and says how old it is. Org work data, not the worker's recordings: outside the read gate.
 */
@Composable
fun BriefingRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var day by remember { mutableStateOf<DayBriefing?>(null) }
    var loading by remember { mutableStateOf(false) }

    fun refresh() = scope.launch {
        loading = true
        val here = CaptureSdk.currentPosition(context)
        CaptureSdk.briefing?.today(here?.lat, here?.lon)?.let { day = it }
        loading = false
    }

    LaunchedEffect(Unit) {
        day = CaptureSdk.briefing?.cached()
        refresh()
        // Work orders, faults and alerts change the briefing; RESYNC after a gap too.
        CaptureSdk.serverChanges.filter { it in REFRESH_ON }.collect { refresh() }
    }
    BackHandler { go(Route.Home) }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(FieldSpacing.page),
        verticalArrangement = Arrangement.spacedBy(FieldSpacing.lg),
    ) {
        ScreenHeader(stringResource(R.string.briefing_title), onBack = { go(Route.Home) }, backLabel = stringResource(R.string.gate_back)) {
            OutlinedButton(
                onClick = { refresh() }, enabled = !loading,
                modifier = Modifier.heightIn(min = 56.dp),
                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            ) {
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(FieldSpacing.xs))
                Text(stringResource(R.string.briefing_refresh))
            }
        }
        val d = day
        val b = d?.briefing
        val made = b?.let { BriefingSpeech.madeAt(it.generatedAt) }
        when {
            d?.noWorkArea == true -> FieldBanner(stringResource(R.string.briefing_no_area), icon = Icons.Outlined.LocationOff, tone = BannerTone.Attention)
            d != null && !d.fresh && b != null && !loading ->
                FieldBanner(stringResource(R.string.briefing_offline, made.orEmpty()), icon = Icons.Outlined.CloudOff, tone = BannerTone.Info)
        }
        if (b == null) {
            Text(
                stringResource(if (loading) R.string.briefing_loading else R.string.briefing_none),
                style = MaterialTheme.typography.bodyLarge,
            )
            return@Column
        }
        if (made != null && d?.fresh == true) {
            Text(stringResource(R.string.briefing_made, made), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        BriefingBody(b)
    }
}

private val REFRESH_ON = setOf("work_order", "hazard_flag", "crew_alert", CaptureSdk.RESYNC)

@Composable
private fun BriefingBody(b: Briefing) {
    b.stormEvents.forEach { s ->
        FieldCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                Text(s.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (s.exercise) StatusBadge(stringResource(R.string.briefing_drill), tone = BadgeTone.Attention)
            }
            if (s.exercise) Text(stringResource(R.string.briefing_drill_note), style = MaterialTheme.typography.bodyMedium)
        }
    }
    b.accessEndsAt?.let(::localTime)?.let { ends ->
        FieldBanner(stringResource(R.string.briefing_access_ends, ends), icon = Icons.Outlined.Schedule, tone = BannerTone.Attention)
    }
    b.territories?.takeIf { it.isNotEmpty() }?.let { ts ->
        SectionHeader(stringResource(R.string.briefing_territories))
        Text(ts.joinToString(", ") { it.name }, style = MaterialTheme.typography.bodyLarge)
    }

    SectionHeader(stringResource(R.string.briefing_work))
    if (b.workOrders.isEmpty()) Text(stringResource(R.string.briefing_no_work), style = MaterialTheme.typography.bodyLarge)
    b.workOrders.sortedBy { it.priority }.forEach { wo ->
        FieldCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                Text(wo.status.replace('_', ' ').replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                StatusBadge(stringResource(R.string.briefing_priority, wo.priority), tone = if (wo.priority <= 1) BadgeTone.Error else BadgeTone.Neutral)
            }
            wo.etr?.let(::localTime)?.let { Text(stringResource(R.string.briefing_etr, it), style = MaterialTheme.typography.bodyMedium) }
        }
    }

    SectionHeader(stringResource(R.string.briefing_faults))
    if (b.hazards.isEmpty()) Text(stringResource(R.string.briefing_no_faults), style = MaterialTheme.typography.bodyLarge)
    b.hazards.sortedWith(compareBy({ severityRank(it.severity) }, { it.distanceM })).forEach { h ->
        FieldCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                Text(FaultCatalog.label(h.hazardType), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                StatusBadge(severityText(h.severity), tone = severityTone(h.severity))
            }
            Text(distance(h.distanceM), style = MaterialTheme.typography.bodyMedium)
        }
    }

    if (b.criticalLoads.isNotEmpty()) {
        SectionHeader(stringResource(R.string.briefing_loads))
        b.criticalLoads.sortedBy { it.distanceM }.forEach { c ->
            FieldCard(Modifier.fillMaxWidth()) {
                Text(c.name, style = MaterialTheme.typography.titleMedium)
                Text("${c.category.replace('_', ' ').replaceFirstChar { it.uppercase() }} · ${distance(c.distanceM)}", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    if (b.crewAlerts.isNotEmpty()) {
        SectionHeader(stringResource(R.string.briefing_alerts))
        b.crewAlerts.sortedBy { it.distanceM }.forEach { a ->
            FieldCard(Modifier.fillMaxWidth()) {
                Text(a.alertType.replace('_', ' ').replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.titleMedium)
                Text(distance(a.distanceM), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private val SEVERITY = listOf("critical", "high", "medium", "low", "info")

private fun severityRank(s: String) = SEVERITY.indexOf(s).let { if (it < 0) SEVERITY.size else it }

private fun severityTone(s: String) = when (s) {
    "critical", "high" -> BadgeTone.Error
    "medium" -> BadgeTone.Attention
    else -> BadgeTone.Neutral
}

@Composable
private fun severityText(s: String) = when (s) {
    "critical" -> stringResource(R.string.briefing_sev_critical)
    "high" -> stringResource(R.string.briefing_sev_high)
    "medium" -> stringResource(R.string.briefing_sev_medium)
    "low" -> stringResource(R.string.briefing_sev_low)
    "info" -> stringResource(R.string.briefing_sev_info)
    else -> s
}

@Composable
private fun distance(m: Double) =
    if (m < 30) stringResource(R.string.briefing_at_work) else stringResource(R.string.briefing_away, FaultGeo.spokenDistance(m))

private fun localTime(iso: String): String? = runCatching {
    DateTimeFormatter.ofPattern("EEEE h:mm a", Locale.US).format(OffsetDateTime.parse(iso).toInstant().atZone(ZoneId.systemDefault()))
}.getOrNull()
