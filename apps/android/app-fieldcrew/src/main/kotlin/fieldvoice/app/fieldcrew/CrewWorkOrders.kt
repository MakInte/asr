package fieldvoice.app.fieldcrew

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.core.workorders.EtrCountdown
import fieldvoice.sync.api.WorkOrder
import fieldvoice.sync.api.WorkOrderStatus
import fieldvoice.sync.workorders.CrewWorkOrders
import fieldvoice.sync.workorders.EtrOutcome
import fieldvoice.sync.workorders.WorkOrderRepository
import fieldvoice.sync.state.Availability
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.SectionHeader
import fieldvoice.ui.components.StatusBadge
import fieldvoice.ui.theme.MonoSmall
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private const val HOUR_MS = 3_600_000L
private const val CLOCK_TICK_MS = 30_000L

/**
 * The crew's open work orders with their ETR counting down (plan 14 T6.19, 15 APP-GDE-2). The crew sets the
 * ETR from now (1, 2 or 4 hours) or clears it; the shift service reminds them 15 minutes before and when it is
 * reached. Shows nothing when the crew has no open work. Refreshes when the server says work orders changed.
 * Setting an ETR needs a connection; offline it shows the last list the phone saw.
 */
@Composable
fun CrewWorkOrdersSection(onMessage: (Int) -> Unit) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var orders by remember { mutableStateOf<CrewWorkOrders?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var busy by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reload) { orders = CaptureSdk.workOrders?.mine() }
    LaunchedEffect(Unit) {
        CaptureSdk.serverChanges.filter { it == "work_order" || it == CaptureSdk.RESYNC }.collect { reload++ }
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(CLOCK_TICK_MS)
        }
    }

    fun setEtr(order: WorkOrder, etrUtcMs: Long?) = scope.launch {
        busy = order.id
        onMessage(
            when (val r = CaptureSdk.workOrders?.setEtr(order, etrUtcMs)) {
                is EtrOutcome.Set -> if (etrUtcMs == null) R.string.work_orders_etr_cleared else R.string.work_orders_etr_set
                EtrOutcome.Changed -> R.string.work_orders_changed
                is EtrOutcome.Refused -> if (r.code == "invalid_transition") R.string.work_orders_closed else R.string.work_orders_not_yours
                is EtrOutcome.Failed, null -> R.string.work_orders_needs_connection
            },
        )
        busy = null
        reload++
    }

    val availability by CaptureSdk.availability.collectAsState()
    val onShift = CaptureSdk.shift.collectAsState().value.phase != UiPhase.OFF

    val list = orders ?: return
    if (list.orders.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
        SectionHeader(stringResource(R.string.work_orders_section))
        if (!list.fresh) {
            Text(
                list.fetchedUtcMs?.let { stringResource(R.string.work_orders_offline, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it))) }
                    ?: stringResource(R.string.work_orders_offline_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        list.orders.forEach { wo ->
            WorkOrderCard(
                wo, now, enabled = busy == null,
                onSet = { hours -> setEtr(wo, System.currentTimeMillis() + hours * HOUR_MS) },
                onClear = { setEtr(wo, null) },
                // Rscribe T7.12: "on my way" tells the dashboard (en_route) with the next state report.
                enRoute = (availability as? Availability.EnRoute)?.workOrderId == wo.id,
                canGo = onShift && wo.status == WorkOrderStatus.ASSIGNED,
                onGo = { going -> CaptureSdk.setAvailability(if (going) Availability.EnRoute(wo.id) else Availability.Free) },
            )
        }
    }
}

@Composable
private fun WorkOrderCard(
    wo: WorkOrder, now: Long, enabled: Boolean, onSet: (Long) -> Unit, onClear: () -> Unit,
    enRoute: Boolean, canGo: Boolean, onGo: (Boolean) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val etr = WorkOrderRepository.etrUtcMs(wo)
    FieldCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Text(WorkOrderRepository.label(wo), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            StatusBadge(stringResource(R.string.work_orders_priority, wo.priority), BadgeTone.Neutral)
        }
        if (etr == null) {
            Text(stringResource(R.string.work_orders_no_etr), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
        } else {
            val left = etr - now
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                StatusBadge(EtrCountdown.short(left), if (left <= 0) BadgeTone.Error else if (left <= 15 * 60_000) BadgeTone.Attention else BadgeTone.Primary)
                Text(
                    stringResource(R.string.work_orders_etr_at, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(etr))),
                    style = MonoSmall, color = cs.primary,
                )
            }
        }
        wo.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (enRoute) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
                StatusBadge(stringResource(R.string.work_orders_en_route), BadgeTone.Primary)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { onGo(false) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.work_orders_not_going))
                }
            }
        } else if (canGo) {
            Button(onClick = { onGo(true) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text(stringResource(R.string.work_orders_on_my_way))
            }
        }
        Text(stringResource(R.string.work_orders_set_from_now), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            listOf(1L to R.string.work_orders_1h, 2L to R.string.work_orders_2h, 4L to R.string.work_orders_4h).forEach { (h, label) ->
                OutlinedButton(
                    onClick = { onSet(h) }, enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                    border = BorderStroke(1.dp, cs.outlineVariant),
                ) { Text(stringResource(label)) }
            }
        }
        if (etr != null) {
            TextButton(onClick = onClear, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.work_orders_clear))
            }
        }
    }
}
