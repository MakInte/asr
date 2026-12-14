package fieldvoice.sync.metrics

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.telemetry.DefaultRedactor
import fieldvoice.core.telemetry.MetricPoint
import fieldvoice.core.telemetry.Metrics
import fieldvoice.core.telemetry.MetricsResource
import fieldvoice.core.telemetry.PhoneMetric
import fieldvoice.sync.result.FetchOutcome
import fieldvoice.sync.result.Fixtures
import fieldvoice.sync.result.ResultFetcher
import fieldvoice.sync.upload.FakeApi
import fieldvoice.sync.upload.LeaseOwners
import fieldvoice.sync.upload.Phone
import fieldvoice.sync.upload.SyncOutcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * T5.18: the phone measures queue lag at the commit and end of speech → result when the result is stored,
 * keeps the measurements in Room, and exports them once online; a refused batch never blocks the next.
 */
@RunWith(RobolectricTestRunner::class)
class MetricsExportTest {
    private val phone = Phone()
    private val api = FakeApi()
    private val recorded = mutableListOf<Triple<PhoneMetric, Double, Map<String, Boolean>>>()
    private val metrics = Metrics { m, v, a -> recorded += Triple(m, v, a) }
    private val logs = mutableListOf<String>()
    private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(File(System.getProperty("fieldvoice.schemasDir"), "phone-metrics.schema.json").readText())

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun exporter(batch: Int = MetricsExporter.BATCH, client: Boolean = true) = MetricsExporter(
        { phone.repo.metrics }, { if (client) api.client() else null }, MetricsResource("0.1.0", 36), DefaultRedactor,
        log = { logs += it }, batchSize = batch,
    )

    private fun stored(n: Int) = runBlocking {
        repeat(n) { phone.repo.metrics.add(MetricPoint.of(PhoneMetric.UPLOAD_QUEUE_LAG, 1_000.0 * (it + 1), mapOf("urgent" to (it % 2 == 0)), phone.clock() + it)!!) }
    }

    // ---- export ---------------------------------------------------------------------------------

    @Test fun `stored measurements go out as batches the API accepts, then are deleted`() {
        stored(5)
        assertEquals(ExportOutcome.Done(5), runBlocking { exporter(batch = 2).exportOnce() })
        assertEquals(3, api.metricBatches.size, "2 + 2 + 1")
        api.metricBatches.forEach { b ->
            val errors = schema.validate(ObjectMapper().readTree(b))
            assertTrue(errors.isEmpty(), "invalid: $errors")
        }
        assertEquals(0, runBlocking { phone.repo.metrics.count() })
        assertTrue(api.log.all { it == "POST /telemetry/metrics" })
    }

    @Test fun `a collector that is down keeps the measurements for the next run`() {
        stored(3)
        api.failNext("/telemetry/metrics", 503, "dependency_unavailable", retryAfter = 5)
        assertIs<ExportOutcome.Retry>(runBlocking { exporter().exportOnce() })
        assertEquals(3, runBlocking { phone.repo.metrics.count() })
        assertEquals(ExportOutcome.Done(3), runBlocking { exporter().exportOnce() })
    }

    @Test fun `a refused batch is dropped, so it never blocks the next one`() {
        stored(3)
        api.failNext("/telemetry/metrics", 422, "schema_invalid_fields")
        assertEquals(ExportOutcome.Done(3), runBlocking { exporter().exportOnce() })
        assertEquals(0, runBlocking { phone.repo.metrics.count() })
        assertTrue(logs.single().contains("422"))
        assertTrue(logs.none { it.contains("pole") })
    }

    @Test fun `a server older than the route (404) drops them too`() {
        stored(1)
        api.failNext("/telemetry/metrics", 404, "not_found")
        assertEquals(ExportOutcome.Done(1), runBlocking { exporter().exportOnce() })
    }

    @Test fun `without the upload credential they wait`() {
        stored(2)
        assertEquals(ExportOutcome.WaitForSignIn, runBlocking { exporter(client = false).exportOnce() })
        assertEquals(2, runBlocking { phone.repo.metrics.count() })
        runBlocking { phone.repo.metrics.remove(phone.repo.metrics.oldest(10).map { it.first }) }
        assertEquals(ExportOutcome.Done(0), runBlocking { exporter(client = false).exportOnce() }, "nothing stored: nothing to wait for")
    }

    // ---- measuring ------------------------------------------------------------------------------

    @Test fun `the upload's commit records the queue lag since the seal`() {
        val sid = phone.record(chunks = 2, urgent = true)
        phone.seal(sid)
        runBlocking { phone.repo.setTiming(sid, sealedUtcMs = phone.clock() - 4_200, speechEndUtcMs = null) }
        assertEquals(SyncOutcome.Done, runBlocking { phone.uploader(api.client(), metrics = metrics).syncOnce(sid, LeaseOwners.WORKER) })
        assertEquals(listOf(Triple(PhoneMetric.UPLOAD_QUEUE_LAG, 4_200.0, mapOf("urgent" to true))), recorded)
    }

    @Test fun `a Session sealed before the seal time existed records nothing`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        assertEquals(SyncOutcome.Done, runBlocking { phone.uploader(api.client(), metrics = metrics).syncOnce(sid, LeaseOwners.WORKER) })
        assertEquals(emptyList(), recorded)
    }

    @Test fun `the first stored result records end of speech to result, once`() {
        val sid = phone.uploaded()
        runBlocking { phone.repo.setTiming(sid, sealedUtcMs = phone.clock(), speechEndUtcMs = phone.clock() - 37_000) }
        val fetcher = ResultFetcher(phone.repo, { api.readClient() }, nowUtcMs = phone.clock, metrics = metrics)
        api.results[sid] = Fixtures.bundle("hazard-pin", sid)
        assertIs<FetchOutcome.Stored>(runBlocking { fetcher.fetchOnce(sid) })
        assertEquals(listOf(Triple(PhoneMetric.SPEECH_END_TO_REPORT, 37_000.0, mapOf("urgent" to false))), recorded)

        api.results[sid] = Fixtures.bundle("hazard-pin", sid, version = 2)
        phone.clock.advance(60_000)
        assertIs<FetchOutcome.Stored>(runBlocking { fetcher.fetchOnce(sid) })
        assertEquals(1, recorded.size, "a refetch after a push is not a new result")
    }

    @Test fun `a result that is not ready yet records nothing`() {
        val sid = phone.uploaded()
        runBlocking { phone.repo.setTiming(sid, sealedUtcMs = phone.clock(), speechEndUtcMs = phone.clock() - 1) }
        val fetcher = ResultFetcher(phone.repo, { api.readClient() }, nowUtcMs = phone.clock, metrics = metrics)
        assertIs<FetchOutcome.NotReady>(runBlocking { fetcher.fetchOnce(sid) })
        assertEquals(emptyList(), recorded)
    }
}
