package fieldvoice.storage.db

import fieldvoice.core.telemetry.MetricPoint
import fieldvoice.core.telemetry.PhoneMetric
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The phone's measurements until they are exported (T5.18). Bounded: past [maxRows] the oldest go first.
 * A row whose metric this build no longer knows is dropped when read, never sent.
 */
class MetricStore(private val dao: MetricPointDao, private val maxRows: Int = MAX_ROWS) {
    suspend fun add(p: MetricPoint) {
        dao.insert(MetricPointEntity(metric = p.metric.name, value = p.value, attrsJson = json.encodeToString(attrs, p.attrs), utcMs = p.utcMs))
        if (dao.count() > maxRows) dao.trim(maxRows)
    }

    /** Up to [limit] of the oldest points with their row ids, for one export batch. */
    suspend fun oldest(limit: Int): List<Pair<Long, MetricPoint>> {
        val rows = dao.oldest(limit)
        val unknown = mutableListOf<Long>()
        val out = rows.mapNotNull { r ->
            val metric = PhoneMetric.entries.firstOrNull { it.name == r.metric }
            val decoded = metric?.let { m -> runCatching { json.decodeFromString(attrs, r.attrsJson) }.getOrNull()?.let { MetricPoint.of(m, r.value, it, r.utcMs) } }
            if (decoded == null) unknown += r.id
            decoded?.let { r.id to it }
        }
        if (unknown.isNotEmpty()) dao.delete(unknown)
        return out
    }

    suspend fun remove(ids: List<Long>) {
        ids.chunked(500).forEach { dao.delete(it) }
    }

    suspend fun count(): Int = dao.count()

    companion object {
        /** A few weeks of a busy phone's measurements (about 30 a shift). */
        const val MAX_ROWS = 5_000
        private val json = Json
        private val attrs = MapSerializer(String.serializer(), Boolean.serializer())
    }
}
