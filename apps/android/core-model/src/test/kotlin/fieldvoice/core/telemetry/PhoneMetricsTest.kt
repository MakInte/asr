package fieldvoice.core.telemetry

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** T5.18: the phone's metrics carry no content, and the batch is what the API accepts. */
class PhoneMetricsTest {
    private val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(File(dir, "phone-metrics.schema.json").readText())
    private val resource = MetricsResource("0.1.0", 36)
    private val t0 = 1_765_390_050_000L

    private fun assertValid(batch: JsonObject) {
        val errors = schema.validate(ObjectMapper().readTree(batch.toString()))
        if (errors.isNotEmpty()) fail("invalid: $errors\n$batch")
    }

    private fun p(metric: PhoneMetric, value: Double, attrs: Map<String, Boolean> = emptyMap(), at: Long = t0) =
        MetricPoint.of(metric, value, attrs, at)!!

    private fun all() = listOf(
        p(PhoneMetric.SPEECH_END_TO_REPORT, 21_500.0, mapOf("urgent" to true)),
        p(PhoneMetric.SPEECH_END_TO_REPORT, 39_700.0, mapOf("urgent" to true), t0 + 40_000),
        p(PhoneMetric.SPEECH_END_TO_REPORT, 5_000.0, mapOf("urgent" to false)),
        p(PhoneMetric.UPLOAD_QUEUE_LAG, 3_400.0, mapOf("urgent" to true)),
        p(PhoneMetric.SHIFT_BATTERY_USED, 11.0, mapOf("charged" to false)),
        p(PhoneMetric.SHIFT_DURATION, 512.0),
    )

    private fun metric(batch: JsonObject, name: String) = batch["resourceMetrics"]!!.jsonArray[0].jsonObject["scopeMetrics"]!!
        .jsonArray[0].jsonObject["metrics"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == name }

    private fun points(batch: JsonObject, name: String) = metric(batch, name)["histogram"]!!.jsonObject["dataPoints"]!!.jsonArray.map { it.jsonObject }

    @Test fun `a batch with every metric validates against the schema the API enforces`() {
        assertValid(OtlpMetrics.encode(all(), resource))
    }

    @Test fun `the enum is the schema's list of metrics, units and attributes`() {
        val oneOf = ObjectMapper().readTree(File(dir, "phone-metrics.schema.json")).at("/\$defs/metric/oneOf")
        assertEquals(PhoneMetric.entries.map { it.wire }, oneOf.map { it.at("/properties/name/const").asText() })
        assertEquals(PhoneMetric.entries.map { it.unit }, oneOf.map { it.at("/properties/unit/const").asText() })
    }

    @Test fun `points with the same attributes become one delta data point over their time span`() {
        val batch = OtlpMetrics.encode(all(), resource)
        val urgent = points(batch, "fv.phone.speech_end_to_report").single { it["attributes"].toString().contains("true") }
        assertEquals("2", urgent["count"]!!.jsonPrimitive.content)
        assertEquals(61_200.0, urgent["sum"]!!.jsonPrimitive.content.toDouble())
        assertEquals((t0 * 1_000_000).toString(), urgent["startTimeUnixNano"]!!.jsonPrimitive.content)
        assertEquals(((t0 + 40_000) * 1_000_000).toString(), urgent["timeUnixNano"]!!.jsonPrimitive.content)
        val buckets = urgent["bucketCounts"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("0", "0", "0", "0", "0", "1", "1", "0", "0", "0", "0", "0", "0"), buckets, "≤ 30 s and ≤ 60 s")
        assertEquals(2, points(batch, "fv.phone.speech_end_to_report").size)
        assertEquals(1, metric(batch, "fv.phone.upload_queue_lag")["histogram"]!!.jsonObject["aggregationTemporality"]!!.jsonPrimitive.content.toInt())
    }

    @Test fun `buckets are upper-inclusive and the last is unbounded`() {
        val bounds = PhoneMetric.SHIFT_DURATION.bounds
        assertEquals(0, OtlpMetrics.bucket(bounds, 0.0))
        assertEquals(0, OtlpMetrics.bucket(bounds, 30.0))
        assertEquals(1, OtlpMetrics.bucket(bounds, 30.5))
        assertEquals(bounds.size, OtlpMetrics.bucket(bounds, 10_000.0))
    }

    @Test fun `values no histogram should hold are refused`() {
        assertNull(MetricPoint.of(PhoneMetric.UPLOAD_QUEUE_LAG, -1.0, emptyMap(), t0))
        assertNull(MetricPoint.of(PhoneMetric.UPLOAD_QUEUE_LAG, Double.NaN, emptyMap(), t0))
        assertNull(MetricPoint.of(PhoneMetric.UPLOAD_QUEUE_LAG, Double.POSITIVE_INFINITY, emptyMap(), t0))
    }

    // ---- no content ----------------------------------------------------------------------------

    private val secrets = listOf(
        "pole down", "Elm St", "41.92031", "-87.6", "01JF3Z8Q4K7M2N5P8R1S3T6V9W", "sam@example.com", "Sam Doe", "eyJhbGciOi",
    )

    @Test fun `attribute keys a metric may not carry are dropped, whatever they are called`() {
        val sneaky = mapOf("urgent" to true, "charged" to true, "pole down on Elm St" to true, "session_01JF3Z8Q4K7M2N5P8R1S3T6V9W" to false)
        PhoneMetric.entries.forEach { m ->
            val point = MetricPoint.of(m, 1.0, sneaky, t0)!!
            assertEquals(m.attrs, point.attrs.keys, m.wire)
        }
        val batch = OtlpMetrics.encode(PhoneMetric.entries.map { MetricPoint.of(it, 1.0, sneaky, t0)!! }, resource)
        assertValid(batch)
        secrets.forEach { assertFalse(batch.toString().contains(it), "the batch contains $it") }
    }

    @Test fun `the app version goes through the Redactor and must look like a version`() {
        val leaky = listOf(
            "0.1.0 built by Sam Doe", "sam@example.com", "41.92031", "https://host/u/sam", "01JF3Z8Q4K7M2N5P8R1S3T6V9W",
            "pole down on Elm St", "",
        )
        leaky.forEach { v ->
            val batch = OtlpMetrics.encode(all(), MetricsResource(v, 36))
            assertValid(batch)
            secrets.forEach { assertFalse(batch.toString().contains(it), "version \"$v\" leaked $it") }
        }
        val scrubbed = Redactor { "1.2.3" }
        assertTrue(OtlpMetrics.encode(all(), MetricsResource("anything", 36), scrubbed).toString().contains("\"1.2.3\""), "the Redactor's output is what is checked")
    }

    /** Every string in any batch is one of ours: names, units, keys, numbers as strings, the version. */
    @Test fun `every string in a batch comes from the closed vocabulary`() {
        val vocabulary = PhoneMetric.entries.flatMap { listOf(it.wire, it.unit) + it.attrs } +
            listOf(OtlpMetrics.SERVICE, OtlpMetrics.SCOPE, "service.name", "service.version", "os.version", "0.1.0", "unknown")
        val strings = mutableListOf<String>()
        fun walk(e: JsonElement) {
            when (e) {
                is JsonObject -> e.values.forEach(::walk)
                is JsonArray -> e.forEach(::walk)
                is JsonPrimitive -> if (e.isString) strings += e.content
            }
        }
        walk(OtlpMetrics.encode(all(), resource))
        val foreign = strings.filterNot { it in vocabulary || it.matches(Regex("[0-9]{1,20}")) }
        assertEquals(emptyList(), foreign)
    }
}
