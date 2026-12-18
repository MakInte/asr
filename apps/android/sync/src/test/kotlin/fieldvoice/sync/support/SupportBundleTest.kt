package fieldvoice.sync.support

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.telemetry.DefaultRedactor
import fieldvoice.core.telemetry.RecentLogTelemetry
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.sync.api.SupportQueueState
import fieldvoice.sync.api.SupportTicketRequest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** T6.21: what "Report a problem" sends carries no content (like T5.18's metrics test). */
class SupportBundleTest {
    private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(File(System.getProperty("fieldvoice.schemasDir"), "support-ticket.schema.json").readText())
    private val queue = SupportQueueState(sessionsPending = 2, chunksPending = 14, revisionsPending = 1, metricsPending = 6, oldestPendingAgeS = 5400)

    private fun json(r: SupportTicketRequest) = FieldVoiceJson.encodeToString(SupportTicketRequest.serializer(), r)

    @Test fun `the bundle validates against the schema and carries no content`() {
        val log = RecentLogTelemetry(Telemetry.NONE)
        // What a careless caller might log: a transcript, a position, a token, a Session's audio path, an e-mail.
        log.event("review_opened", mapOf("phrase" to "\"transformer down on main street\""))
        log.event("location_fix", mapOf("lat" to 41.881234, "lon" to -87.623177))
        log.event("auth_refresh", mapOf("header" to "Bearer eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln"))
        log.error("chunk_write_failed", IllegalStateException("/data/user/0/app/files/sessions/01JF3Z8Q4K7M2N5P8R1S3T6V9W/0001.flac"))
        log.event("user", mapOf("email" to "sam@utility.example"))
        val lines = log.recent() + "raw line from elsewhere lat=41.881234 token=abc123secret /storage/emulated/0/x.flac"

        val body = json(SupportBundle.build("Uploads stuck since this morning.", "0.1.0", 35, lines, queue, DefaultRedactor))

        val errors = schema.validate(ObjectMapper().readTree(body))
        assertTrue(errors.isEmpty(), "invalid: $errors")
        for (leak in listOf("transformer", "41.88", "87.62", "eyJ", "abc123secret", "01JF3Z8Q4K7M2N5P8R1S3T6V9W", ".flac", "sam@")) {
            assertFalse(leak in body, "$leak leaked: $body")
        }
        assertTrue("\"sessions_pending\":2" in body && "\"oldest_pending_age_s\":5400" in body, body)
    }

    @Test fun `only the newest lines go, each cut to the schema's length`() {
        val lines = (1..250).map { "line_$it " + "x".repeat(3000) }
        val r = SupportBundle.build("x", "0.1.0", 35, lines, queue, DefaultRedactor)
        assertEquals(SupportBundle.MAX_LINES, r.logs.size)
        assertTrue(r.logs.first().startsWith("line_51 "))
        assertTrue(r.logs.all { it.length <= SupportBundle.MAX_LINE })
    }

    @Test fun `versions are cut to what the schema allows, and an empty description is refused`() {
        val r = SupportBundle.build("  it froze  ", "0.1.0 (debug build)", 35, emptyList(), queue, DefaultRedactor)
        assertEquals("it froze", r.description)
        assertEquals("0.1.0", r.appVersion)
        assertEquals("35", r.osVersion)
        assertTrue(schema.validate(ObjectMapper().readTree(json(r))).isEmpty())
        assertFailsWith<IllegalArgumentException> { SupportBundle.build("   ", "0.1.0", 35, emptyList(), queue, DefaultRedactor) }
    }
}
