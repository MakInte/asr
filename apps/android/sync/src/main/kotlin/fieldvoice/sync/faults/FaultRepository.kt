package fieldvoice.sync.faults

import fieldvoice.core.faults.FaultGeo
import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.FaultCacheDao
import fieldvoice.storage.db.FaultCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.sync.api.HazardFlagCreate
import fieldvoice.sync.api.HazardFlagList
import fieldvoice.sync.api.HazardFlagTransition
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.reportEtag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.UUID

/** The fault operations the repository needs; [ReadClient] in the app, a fake in tests. */
interface FaultApi {
    fun list(lat: Double, lon: Double): ApiResult<HazardFlagList>
    fun create(request: HazardFlagCreate, idempotencyKey: String): ApiResult<HazardFlag>
    fun move(fid: String, ifMatch: String, request: HazardFlagTransition, idempotencyKey: String): ApiResult<HazardFlag>

    companion object {
        fun of(client: ReadClient): FaultApi = object : FaultApi {
            override fun list(lat: Double, lon: Double) = client.listHazardFlags(lat, lon)
            override fun create(request: HazardFlagCreate, idempotencyKey: String) = client.createHazardFlag(request, idempotencyKey)
            override fun move(fid: String, ifMatch: String, request: HazardFlagTransition, idempotencyKey: String) =
                client.transitionHazardFlag(fid, ifMatch, request, idempotencyKey)
        }
    }
}

/** Nearby faults, nearest first. [fresh] false: the server couldn't be reached and these are the cached ones. */
data class NearbyFaults(val faults: List<HazardFlag>, val fresh: Boolean, val fetchedUtcMs: Long?)

sealed interface FileOutcome {
    data class Filed(val flag: HazardFlag) : FileOutcome

    /** An open fault of the same type is within 150 ft (T6.37): ask "Add to the existing report?". */
    data class PossibleDuplicate(val existing: List<HazardFlag>) : FileOutcome
    data class Failed(val failure: ApiFailure) : FileOutcome
}

sealed interface MoveOutcome {
    data class Moved(val flag: HazardFlag) : MoveOutcome

    /** Someone else changed it first (412): here is the fault as it is now. */
    data class Changed(val current: HazardFlag?) : MoveOutcome

    /** The role or the state machine refused it (403, 409). */
    data class Refused(val code: String?) : MoveOutcome
    data class Failed(val failure: ApiFailure) : MoveOutcome
}

/**
 * Faults near the worker (plan 14 T6.12, T6.13, T6.37). Lists come from the server when it answers and are
 * kept in Room for when it doesn't (15 APP-FLT-2); distances are recomputed from where the worker is now.
 * Filing and moving need a connection: a fault spoken through the Hazard button is queued like any
 * recording, and the server files its fault when the Report is confirmed.
 */
class FaultRepository(
    private val dao: () -> FaultCacheDao,
    private val api: () -> FaultApi?,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val newKey: () -> String = { UUID.randomUUID().toString() },
) {
    suspend fun nearby(lat: Double, lon: Double): NearbyFaults {
        val client = api()
        val r = client?.let { runInterruptible(Dispatchers.IO) { it.list(lat, lon) } }
        if (r is ApiResult.Ok) {
            val now = nowUtcMs()
            dao().replaceAll(r.value.flags.map { it.toRow(now) })
            return NearbyFaults(sorted(r.value.flags, lat, lon), fresh = true, fetchedUtcMs = now)
        }
        val rows = dao().all()
        val flags = rows.mapNotNull { runCatching { FieldVoiceJson.decodeFromString(HazardFlag.serializer(), it.json) }.getOrNull() }
        return NearbyFaults(sorted(flags.filter { it.status.open || it.status == FaultStatus.REMEDIATED }, lat, lon), fresh = false, rows.minOfOrNull { it.fetchedUtcMs })
    }

    /** The cached faults still to fix (red pins), for the approach alert (T6.14). No network. */
    suspend fun cachedOpen(): List<HazardFlag> = dao().all()
        .mapNotNull { runCatching { FieldVoiceJson.decodeFromString(HazardFlag.serializer(), it.json) }.getOrNull() }
        .filter { it.status.open }

    suspend fun file(hazardType: String, severity: Severity, lat: Double, lon: Double, note: String? = null, confirmNew: Boolean = false): FileOutcome {
        val client = api() ?: return FileOutcome.Failed(ApiFailure.NoCredential)
        val body = HazardFlagCreate(hazardType, severity, point(lat, lon), note?.takeIf { it.isNotBlank() }, confirmNew.takeIf { it })
        return when (val r = runInterruptible(Dispatchers.IO) { client.create(body, newKey()) }) {
            is ApiResult.Ok -> FileOutcome.Filed(r.value).also { dao().upsert(r.value.toRow(nowUtcMs())) }
            is ApiFailure.Http -> if (r.status == 409 && r.problem?.code == "possible_duplicate") {
                FileOutcome.PossibleDuplicate(r.problem.existing.orEmpty())
            } else {
                FileOutcome.Failed(r)
            }
            is ApiFailure -> FileOutcome.Failed(r)
        }
    }

    suspend fun move(flag: HazardFlag, to: FaultStatus, lat: Double? = null, lon: Double? = null, duplicateOf: String? = null): MoveOutcome {
        val client = api() ?: return MoveOutcome.Failed(ApiFailure.NoCredential)
        val body = HazardFlagTransition(to, if (lat != null && lon != null) point(lat, lon) else null, duplicateOf)
        return when (val r = runInterruptible(Dispatchers.IO) { client.move(flag.id, reportEtag(flag.version), body, newKey()) }) {
            is ApiResult.Ok -> MoveOutcome.Moved(r.value).also { dao().upsert(r.value.toRow(nowUtcMs())) }
            is ApiFailure.Http -> when (r.status) {
                412 -> MoveOutcome.Changed(r.problem?.flag).also { c -> c.current?.let { dao().upsert(it.toRow(nowUtcMs())) } }
                403, 409 -> MoveOutcome.Refused(r.problem?.code)
                else -> MoveOutcome.Failed(r)
            }
            is ApiFailure -> MoveOutcome.Failed(r)
        }
    }

    private fun sorted(flags: List<HazardFlag>, lat: Double, lon: Double) =
        flags.map { it.copy(distanceM = FaultGeo.distanceM(lat, lon, it.lat, it.lon)) }.sortedBy { it.distanceM }

    private fun HazardFlag.toRow(now: Long) =
        FaultCacheEntity(id, FieldVoiceJson.encodeToString(HazardFlag.serializer(), copy(distanceM = null, history = emptyList())), lat, lon, status.wire, now)

    companion object {
        fun point(lat: Double, lon: Double) = GeoPoint("Point", listOf(lon, lat))
    }
}
