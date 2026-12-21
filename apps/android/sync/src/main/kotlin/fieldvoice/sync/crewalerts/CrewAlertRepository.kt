package fieldvoice.sync.crewalerts

import fieldvoice.core.faults.FaultGeo
import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.CrewAlertCacheDao
import fieldvoice.storage.db.CrewAlertCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.api.CrewAlertCreate
import fieldvoice.sync.api.CrewAlertList
import fieldvoice.sync.api.CrewAlertStatus
import fieldvoice.sync.api.CrewAlertType
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.time.OffsetDateTime
import java.util.Collections
import java.util.UUID

/** The crew alert operations the repository needs; [ReadClient] in the app, a fake in tests. */
interface CrewAlertApi {
    fun list(lat: Double, lon: Double): ApiResult<CrewAlertList>
    fun create(request: CrewAlertCreate, idempotencyKey: String): ApiResult<CrewAlert>
    fun clear(aid: String): ApiResult<CrewAlert>

    companion object {
        fun of(client: ReadClient): CrewAlertApi = object : CrewAlertApi {
            override fun list(lat: Double, lon: Double) = client.listCrewAlerts(lat, lon)
            override fun create(request: CrewAlertCreate, idempotencyKey: String) = client.createCrewAlert(request, idempotencyKey)
            override fun clear(aid: String) = client.clearCrewAlert(aid)
        }
    }
}

/** Active alerts near the worker, nearest first. [fresh] false: the server couldn't be reached and these are the cached ones. */
data class NearbyAlerts(val alerts: List<CrewAlert>, val fresh: Boolean, val fetchedUtcMs: Long?)

sealed interface ReportOutcome {
    data class Reported(val alert: CrewAlert) : ReportOutcome
    data class Failed(val failure: ApiFailure) : ReportOutcome
}

sealed interface ClearOutcome {
    data class Cleared(val alert: CrewAlert) : ClearOutcome

    /** Someone cleared it first, it expired, or it is gone (409, 404): either way it is no longer shown. */
    data class Gone(val code: String?) : ClearOutcome
    data class Failed(val failure: ApiFailure) : ClearOutcome
}

/**
 * Alerts from other crews (plan 14 T6.15, 15 APP-ALR-1..3): roadblocks and flooding near the worker. Lists come
 * from the server when it answers and are kept in Room for when it doesn't; offline, the phone drops an alert
 * once its `expires_at` passes (12 h for a roadblock, 24 h for flooding by default), so a stale one never
 * shows. Reporting and clearing need a connection: the point of an alert is that other crews hear it now.
 */
class CrewAlertRepository(
    private val dao: () -> CrewAlertCacheDao,
    private val api: () -> CrewAlertApi?,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val newKey: () -> String = { UUID.randomUUID().toString() },
) {
    /** Ids this phone reported since the app started: the reporter isn't told about their own alert. */
    private val reportedHere: MutableSet<String> = Collections.synchronizedSet(HashSet())

    fun reportedHere(id: String): Boolean = id in reportedHere

    suspend fun nearby(lat: Double, lon: Double): NearbyAlerts {
        val client = api()
        val r = client?.let { runInterruptible(Dispatchers.IO) { it.list(lat, lon) } }
        val now = nowUtcMs()
        if (r is ApiResult.Ok) {
            val active = r.value.alerts.filter { it.status == CrewAlertStatus.ACTIVE }
            dao().replaceAll(active.mapNotNull { it.toRow(now) })
            return NearbyAlerts(sorted(active, lat, lon), fresh = true, fetchedUtcMs = now)
        }
        val rows = dao().all()
        val alerts = rows.filter { it.expiresUtcMs > now }
            .mapNotNull { runCatching { FieldVoiceJson.decodeFromString(CrewAlert.serializer(), it.json) }.getOrNull() }
        return NearbyAlerts(sorted(alerts, lat, lon), fresh = false, rows.minOfOrNull { it.fetchedUtcMs })
    }

    suspend fun report(type: CrewAlertType, lat: Double, lon: Double, note: String? = null): ReportOutcome {
        val client = api() ?: return ReportOutcome.Failed(ApiFailure.NoCredential)
        val body = CrewAlertCreate(type, GeoPoint("Point", listOf(lon, lat)), note?.takeIf { it.isNotBlank() })
        return when (val r = runInterruptible(Dispatchers.IO) { client.create(body, newKey()) }) {
            is ApiResult.Ok -> {
                reportedHere += r.value.id
                r.value.toRow(nowUtcMs())?.let { dao().upsert(it) }
                ReportOutcome.Reported(r.value)
            }
            is ApiFailure -> ReportOutcome.Failed(r)
        }
    }

    suspend fun clear(alert: CrewAlert): ClearOutcome {
        val client = api() ?: return ClearOutcome.Failed(ApiFailure.NoCredential)
        return when (val r = runInterruptible(Dispatchers.IO) { client.clear(alert.id) }) {
            is ApiResult.Ok -> ClearOutcome.Cleared(r.value).also { dao().delete(alert.id) }
            is ApiFailure.Http -> if (r.status == 409 || r.status == 404) {
                ClearOutcome.Gone(r.problem?.code).also { dao().delete(alert.id) }
            } else {
                ClearOutcome.Failed(r)
            }
            is ApiFailure -> ClearOutcome.Failed(r)
        }
    }

    private fun sorted(alerts: List<CrewAlert>, lat: Double, lon: Double) =
        alerts.map { it.copy(distanceM = FaultGeo.distanceM(lat, lon, it.lat, it.lon)) }.sortedBy { it.distanceM }

    /** Null when the server's `expires_at` doesn't parse: an alert the phone can't expire isn't kept. */
    private fun CrewAlert.toRow(now: Long): CrewAlertCacheEntity? {
        val expires = expiresUtcMs(this) ?: return null
        return CrewAlertCacheEntity(id, FieldVoiceJson.encodeToString(CrewAlert.serializer(), copy(distanceM = null)), expires, now)
    }

    companion object {
        fun expiresUtcMs(alert: CrewAlert): Long? =
            runCatching { OffsetDateTime.parse(alert.expiresAt).toInstant().toEpochMilli() }.getOrNull()
    }
}
