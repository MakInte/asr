package fieldvoice.sync.briefing

import fieldvoice.core.faults.FaultGeo
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.BriefingCacheDao
import fieldvoice.storage.db.BriefingCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.Briefing
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.faults.FaultCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The briefing call the repository needs; [ReadClient] in the app, a fake in tests. */
fun interface BriefingApi {
    fun get(lat: Double?, lon: Double?): ApiResult<Briefing>

    companion object {
        fun of(client: ReadClient): BriefingApi = BriefingApi { lat, lon -> client.getBriefing(lat, lon) }
    }
}

/**
 * The day's briefing. [fresh] false: the server couldn't be reached (or had no work area) and this is the
 * last one kept, from [fetchedUtcMs]. [briefing] null: none yet; [noWorkArea] says why when the server
 * answered that the crew has no open work orders and the phone had no position to send.
 */
data class DayBriefing(val briefing: Briefing?, val fresh: Boolean, val fetchedUtcMs: Long?, val noWorkArea: Boolean = false)

/**
 * The pre-job briefing (plan 14 T6.35, X12): open faults, critical loads and crew alerts around the crew's
 * work orders and the worker's position. Kept in Room (one row, SQLCipher) so the briefing screen shows the
 * last one without signal. Read-only: nothing here starts capture.
 */
class BriefingRepository(
    private val dao: () -> BriefingCacheDao,
    private val api: () -> BriefingApi?,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun today(lat: Double? = null, lon: Double? = null): DayBriefing {
        val r = api()?.let { c -> runInterruptible(Dispatchers.IO) { c.get(lat, lon) } }
        if (r is ApiResult.Ok) {
            val now = nowUtcMs()
            dao().put(BriefingCacheEntity(json = FieldVoiceJson.encodeToString(Briefing.serializer(), r.value), fetchedUtcMs = now))
            return DayBriefing(r.value, fresh = true, fetchedUtcMs = now)
        }
        val noArea = r is ApiFailure.Http && r.status == 422 && r.problem?.code == NO_WORK_AREA
        return cached().copy(noWorkArea = noArea)
    }

    /** The last briefing kept, without asking the server. */
    suspend fun cached(): DayBriefing {
        val row = dao().get() ?: return DayBriefing(null, fresh = false, fetchedUtcMs = null)
        val b = runCatching { FieldVoiceJson.decodeFromString(Briefing.serializer(), row.json) }.getOrNull()
        return DayBriefing(b, fresh = false, fetchedUtcMs = row.fetchedUtcMs.takeIf { b != null })
    }

    companion object {
        const val NO_WORK_AREA = "no_work_area"
    }
}

/**
 * What the phone says at shift start (T6.35): the storm, when a guest's access ends, the crew's work, then the
 * most severe open faults, the critical loads and crew alerts near the work, a few of each. Distances are from
 * the nearest point of the day's work, as the server measured them. Short sentences, so a hand-free worker
 * hears each one whole.
 */
object BriefingSpeech {
    const val MOST = 3
    private val SEVERITY = listOf("critical", "high", "medium", "low", "info")

    fun lines(b: Briefing, zone: ZoneId = ZoneId.systemDefault()): List<String> = buildList {
        add("Today's briefing.")
        b.stormEvents.firstOrNull()?.let { s ->
            add(if (s.exercise) "Storm drill: ${s.name}. This is an exercise." else "Storm: ${s.name}.")
        }
        b.accessEndsAt?.let { ends -> endsAt(ends, zone)?.let { add("Your access ends $it.") } }
        add(
            when (val n = b.workOrders.size) {
                0 -> "Your crew has no open work orders."
                1 -> "Your crew has 1 open work order."
                else -> "Your crew has $n open work orders."
            },
        )
        val faults = b.hazards.sortedWith(compareBy({ SEVERITY.indexOf(it.severity).let { i -> if (i < 0) SEVERITY.size else i } }, { it.distanceM }))
        when (faults.size) {
            0 -> add("No open faults near your work.")
            1 -> add("1 open fault near your work.")
            else -> add("${faults.size} open faults near your work.")
        }
        faults.take(MOST).forEach { h ->
            add("${h.severity.replaceFirstChar { it.uppercase() }}: ${FaultCatalog.label(h.hazardType)}, ${away(h.distanceM)}.")
        }
        if (b.criticalLoads.isNotEmpty()) {
            add(if (b.criticalLoads.size == 1) "1 critical load near your work." else "${b.criticalLoads.size} critical loads near your work.")
            b.criticalLoads.take(MOST).forEach { c -> add("${c.name}, ${words(c.category)}, ${away(c.distanceM)}.") }
        }
        if (b.crewAlerts.isNotEmpty()) {
            b.crewAlerts.take(MOST).forEach { a -> add("Crew alert: ${alert(a.alertType)}, ${away(a.distanceM)}.") }
        }
    }

    private fun away(m: Double) = if (m < 30) "at your work" else "${FaultGeo.spokenDistance(m)} away"

    private fun words(code: String) = code.replace('_', ' ')

    private fun alert(type: String) = when (type) {
        "roadblock" -> "road blocked"
        else -> words(type)
    }

    private fun endsAt(iso: String, zone: ZoneId): String? = runCatching {
        val t = OffsetDateTime.parse(iso).toInstant().atZone(zone)
        DateTimeFormatter.ofPattern("EEEE 'at' h:mm a", Locale.US).format(t)
    }.getOrNull()

    /** For a screen: when the briefing was made, in the phone's time zone. */
    fun madeAt(iso: String, zone: ZoneId = ZoneId.systemDefault()): String? = runCatching {
        DateTimeFormatter.ofPattern("EEE h:mm a", Locale.US).format(Instant.from(OffsetDateTime.parse(iso)).atZone(zone))
    }.getOrNull()
}
