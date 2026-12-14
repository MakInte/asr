package fieldvoice.core.telemetry

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The phone's OpenTelemetry metrics (T5.18, 07 §7, schemas/phone-metrics.schema.json). A closed list: each
 * metric has its unit, histogram bounds and the only attribute keys it may carry. Attribute values are
 * booleans, so no transcript, place, ID or name can be passed in; the API refuses any batch that isn't
 * this shape before it reaches the collector. Order matters: it is the schema's.
 */
enum class PhoneMetric(val wire: String, val unit: String, val bounds: List<Double>, val attrs: Set<String>) {
    /** End of speech (`SessionManifest.speechEndUtcMs`, as the server computes it) → the result stored on the phone. */
    SPEECH_END_TO_REPORT("fv.phone.speech_end_to_report", "ms", LATENCY_MS, setOf(MetricAttr.URGENT)),

    /** Queue lag: the Session sealed → its upload committed (the signed receipt verified). */
    UPLOAD_QUEUE_LAG("fv.phone.upload_queue_lag", "ms", LATENCY_MS, setOf(MetricAttr.URGENT)),

    /** Percentage points used over one shift. `charged`: on a charger at the end, or the level rose. */
    SHIFT_BATTERY_USED("fv.phone.shift_battery_used", "%", listOf(1.0, 2.0, 5.0, 10.0, 15.0, 20.0, 30.0, 50.0, 75.0), setOf(MetricAttr.CHARGED)),

    /** How long the shift ran, so battery per hour can be derived. */
    SHIFT_DURATION("fv.phone.shift_duration", "min", listOf(30.0, 60.0, 120.0, 240.0, 360.0, 480.0, 600.0, 720.0), emptySet()),
}

/** The attribute keys; every value is a boolean. */
object MetricAttr {
    const val URGENT = "urgent"
    const val CHARGED = "charged"
}

private val LATENCY_MS = listOf(1e3, 2e3, 5e3, 1e4, 2e4, 3e4, 6e4, 1.2e5, 3e5, 6e5, 1.8e6, 3.6e6)

/** One measurement. Build with [of], which drops what the metric may not carry. */
data class MetricPoint(val metric: PhoneMetric, val value: Double, val attrs: Map<String, Boolean>, val utcMs: Long) {
    companion object {
        /** Null for a value no histogram should hold (negative, NaN, infinite). Unknown attribute keys are dropped. */
        fun of(metric: PhoneMetric, value: Double, attrs: Map<String, Boolean>, utcMs: Long): MetricPoint? {
            if (!value.isFinite() || value < 0) return null
            return MetricPoint(metric, value, attrs.filterKeys { it in metric.attrs }.toSortedMap(), utcMs)
        }
    }
}

/** Where measurements go: the app stores them until it is online (storage's `MetricStore`). */
fun interface Metrics {
    fun record(metric: PhoneMetric, value: Double, attrs: Map<String, Boolean>)

    companion object {
        val NONE = Metrics { _, _, _ -> }
    }
}

/** What the batch says about its sender: the app version and Android level, never the phone or its user. */
data class MetricsResource(val appVersion: String, val androidSdk: Int)

/**
 * A batch of [MetricPoint]s as an OTLP/HTTP JSON `ExportMetricsServiceRequest` (phone-metrics.schema.json).
 * Points with the same metric and attributes become one **delta** histogram data point covering their time
 * span. The one free string, the app version, goes through the [Redactor] and must then look like a version.
 */
object OtlpMetrics {
    const val SERVICE = "fieldvoice-android"
    const val SCOPE = "fieldvoice.phone"
    private const val SCOPE_VERSION = "1"
    private const val DELTA = 1
    private const val MAX_POINTS_PER_METRIC = 8
    private val VERSION = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,31}")

    fun encode(points: List<MetricPoint>, resource: MetricsResource, redactor: Redactor = DefaultRedactor): JsonObject {
        require(points.isNotEmpty()) { "an empty batch" }
        val metrics = PhoneMetric.entries.mapNotNull { metric ->
            val series = points.filter { it.metric == metric }.groupBy { it.attrs }
            if (series.isEmpty()) return@mapNotNull null
            require(series.size <= MAX_POINTS_PER_METRIC) { "${metric.wire}: ${series.size} attribute sets" }
            buildJsonObject {
                put("name", metric.wire)
                put("unit", metric.unit)
                putJsonObject("histogram") {
                    put("aggregationTemporality", DELTA)
                    put("dataPoints", JsonArray(series.map { (attrs, ps) -> point(metric, attrs, ps) }))
                }
            }
        }
        return buildJsonObject {
            putJsonArray("resourceMetrics") {
                add(
                    buildJsonObject {
                        putJsonObject("resource") { put("attributes", resource(resource, redactor)) }
                        putJsonArray("scopeMetrics") {
                            add(
                                buildJsonObject {
                                    putJsonObject("scope") {
                                        put("name", SCOPE)
                                        put("version", SCOPE_VERSION)
                                    }
                                    put("metrics", JsonArray(metrics))
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    /** The bucket a value falls in: OTLP buckets are `(bounds[i-1], bounds[i]]`, the last one unbounded. */
    fun bucket(bounds: List<Double>, value: Double): Int = bounds.indexOfFirst { value <= it }.let { if (it < 0) bounds.size else it }

    private fun point(metric: PhoneMetric, attrs: Map<String, Boolean>, ps: List<MetricPoint>): JsonObject {
        val counts = LongArray(metric.bounds.size + 1)
        ps.forEach { counts[bucket(metric.bounds, it.value)]++ }
        return buildJsonObject {
            putJsonArray("attributes") {
                attrs.forEach { (k, v) ->
                    add(buildJsonObject { put("key", k); putJsonObject("value") { put("boolValue", v) } })
                }
            }
            put("startTimeUnixNano", nanos(ps.minOf { it.utcMs }))
            put("timeUnixNano", nanos(ps.maxOf { it.utcMs }))
            put("count", ps.size.toString())
            put("sum", ps.sumOf { it.value })
            put("min", ps.minOf { it.value })
            put("max", ps.maxOf { it.value })
            put("bucketCounts", JsonArray(counts.map { JsonPrimitive(it.toString()) }))
            put("explicitBounds", JsonArray(metric.bounds.map(::JsonPrimitive)))
        }
    }

    private fun nanos(utcMs: Long) = (maxOf(0L, utcMs) * 1_000_000).toString()

    private fun resource(r: MetricsResource, redactor: Redactor) = buildJsonArray {
        fun attr(k: String, v: String) = add(buildJsonObject { put("key", k); putJsonObject("value") { put("stringValue", v) } })
        attr("service.name", SERVICE)
        val version = redactor.scrub(r.appVersion).trim()
        attr("service.version", if (VERSION.matches(version)) version else "unknown")
        if (r.androidSdk in 10..999) attr("os.version", r.androidSdk.toString())
    }
}
