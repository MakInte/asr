package fieldvoice.sync.workorders

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.workorders.EtrTimer
import fieldvoice.storage.db.WorkOrderCacheDao
import fieldvoice.storage.db.WorkOrderCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.WorkOrder
import fieldvoice.sync.api.WorkOrderList
import fieldvoice.sync.api.WorkOrderPatch
import fieldvoice.sync.api.WorkOrderStatus
import fieldvoice.sync.api.reportEtag
import fieldvoice.sync.faults.FaultCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/** The work order operations the repository needs; [ReadClient] in the app, a fake in tests. */
interface WorkOrderApi {
    fun list(): ApiResult<WorkOrderList>
    fun update(woId: String, ifMatch: String, patch: WorkOrderPatch): ApiResult<WorkOrder>

    companion object {
        fun of(client: ReadClient): WorkOrderApi = object : WorkOrderApi {
            override fun list() = client.listWorkOrders()
            override fun update(woId: String, ifMatch: String, patch: WorkOrderPatch) = client.updateWorkOrder(woId, ifMatch, patch)
        }
    }
}

/** The crew's open work orders, most urgent first. [fresh] false: the server couldn't be reached and these are the cached ones. */
data class CrewWorkOrders(val orders: List<WorkOrder>, val fresh: Boolean, val fetchedUtcMs: Long?)

/** What came of a work order change: its ETR ([WorkOrderRepository.setEtr]) or its status ([WorkOrderRepository.setStatus]). */
sealed interface EtrOutcome {
    data class Set(val order: WorkOrder) : EtrOutcome

    /** Someone else changed the work order first (412): refresh and try again. */
    data object Changed : EtrOutcome

    /** Not this crew's, or it is closed (403, 404, 409). */
    data class Refused(val code: String?) : EtrOutcome
    data class Failed(val failure: ApiFailure) : EtrOutcome
}

/**
 * The crew's work orders and their ETRs (plan 14 T6.19, 15 APP-GDE-2). Lists come from the server when it
 * answers and are kept in Room, so the countdown and its reminders go on without signal. Only work orders
 * still being worked are kept. Setting an ETR needs a connection: a supervisor and the dashboard see it at once.
 */
class WorkOrderRepository(
    private val dao: () -> WorkOrderCacheDao,
    private val api: () -> WorkOrderApi?,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun mine(): CrewWorkOrders {
        val client = api()
        val r = client?.let { runInterruptible(Dispatchers.IO) { it.list() } }
        if (r is ApiResult.Ok) {
            val now = nowUtcMs()
            val active = r.value.workOrders.filter { it.status.active }
            dao().replaceAll(active.map { it.toRow(now) })
            return CrewWorkOrders(active, fresh = true, fetchedUtcMs = now)
        }
        val rows = dao().all()
        return CrewWorkOrders(sorted(decode(rows)), fresh = false, rows.minOfOrNull { it.fetchedUtcMs })
    }

    /** Sets the ETR to [etrUtcMs] (to the minute), or clears it when null. */
    suspend fun setEtr(order: WorkOrder, etrUtcMs: Long?): EtrOutcome {
        val patch = if (etrUtcMs == null) {
            WorkOrderPatch(clearEtr = true)
        } else {
            WorkOrderPatch(etr = Instant.ofEpochMilli(etrUtcMs).truncatedTo(ChronoUnit.MINUTES).toString())
        }
        return update(order, patch)
    }

    /**
     * Rscribe T8.5: moves the work order to [status] (the crew's moves: assigned → in progress → complete). A
     * closed one stays in the cache, hidden, until the next list replaces it.
     */
    suspend fun setStatus(order: WorkOrder, status: WorkOrderStatus, reason: String? = null): EtrOutcome =
        update(order, WorkOrderPatch(status = status, reason = reason))

    private suspend fun update(order: WorkOrder, patch: WorkOrderPatch): EtrOutcome {
        val client = api() ?: return EtrOutcome.Failed(ApiFailure.NoCredential)
        return when (val r = runInterruptible(Dispatchers.IO) { client.update(order.id, reportEtag(order.version), patch) }) {
            is ApiResult.Ok -> EtrOutcome.Set(r.value).also { dao().upsert(r.value.toRow(nowUtcMs())) }
            is ApiFailure.Http -> when (r.status) {
                412 -> EtrOutcome.Changed
                403, 404, 409 -> EtrOutcome.Refused(r.problem?.code)
                else -> EtrOutcome.Failed(r)
            }
            is ApiFailure -> EtrOutcome.Failed(r)
        }
    }

    /** The cached ETRs to count down, for the shift's reminders. No network. */
    suspend fun timers(): List<EtrTimer> = decode(dao().all()).mapNotNull { wo ->
        etrUtcMs(wo)?.let { EtrTimer(wo.id, it, label(wo)) }
    }

    private fun decode(rows: List<WorkOrderCacheEntity>) =
        rows.mapNotNull { runCatching { FieldVoiceJson.decodeFromString(WorkOrder.serializer(), it.json) }.getOrNull() }
            .filter { it.status.active }

    private fun sorted(orders: List<WorkOrder>) = orders.sortedWith(compareBy({ it.priority }, { it.createdAt }))

    private fun WorkOrder.toRow(now: Long) =
        WorkOrderCacheEntity(id, FieldVoiceJson.encodeToString(WorkOrder.serializer(), this), etrUtcMs(this), now)

    companion object {
        fun etrUtcMs(wo: WorkOrder): Long? =
            wo.etr?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

        /** What a work order is called aloud and on its card: its first fault, and how many more. */
        fun label(wo: WorkOrder): String {
            val first = wo.flags.firstOrNull() ?: return "your work order"
            val more = wo.flags.size - 1
            return FaultCatalog.label(first.hazardType) + if (more > 0) " and $more more" else ""
        }
    }
}
