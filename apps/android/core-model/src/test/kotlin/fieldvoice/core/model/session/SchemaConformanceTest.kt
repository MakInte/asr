package fieldvoice.core.model.session

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.model.review.ReviewBundle
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * T0.6: the Kotlin models agree with /schemas.
 * 1. Every shared example decodes and re-encodes to the same JSON (lossless on the golden corpus).
 * 2. Everything Kotlin encodes validates against the schema.
 * 3. Kotlin knows exactly the event types the schema defines.
 */
class SchemaConformanceTest {
    private val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val json = FieldVoiceJson
    private val mapper = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)

    private fun schema(name: String): JsonSchema = factory.getSchema(File(dir, "$name.schema.json").readText())

    private fun assertValid(schema: JsonSchema, element: JsonElement, what: String) {
        val errors = schema.validate(mapper.readTree(element.toString()))
        if (errors.isNotEmpty()) fail("$what is invalid: $errors\n$element")
    }

    /**
     * Semantic JSON equality: null and absent are the same (explicitNulls = false), and numbers
     * compare by value (41.9200 == 41.92, 6 == 6.0).
     */
    private fun stripNulls(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.filterValues { it !is JsonNull }.mapValues { stripNulls(it.value) })
        is JsonArray -> JsonArray(e.map(::stripNulls))
        is JsonPrimitive -> if (!e.isString && e.content.toBigDecimalOrNull() != null) {
            JsonPrimitive(e.content.toBigDecimal().stripTrailingZeros().toPlainString())
        } else e
        else -> e
    }

    private fun <T> assertRoundTrip(serializer: KSerializer<T>, original: JsonElement, schema: JsonSchema, what: String) {
        val decoded = json.decodeFromJsonElement(serializer, original)
        val encoded = json.encodeToJsonElement(serializer, decoded)
        assertEquals(stripNulls(original), stripNulls(encoded), "$what did not round-trip")
        assertValid(schema, encoded, what)
    }

    private fun lines(f: File) = f.readLines().filter(String::isNotBlank).map { json.parseToJsonElement(it) }

    private val sessions = File(dir, "examples").listFiles { f -> f.name.startsWith("session-") }!!.sortedBy { it.name }

    @Test fun `examples exist`() = assertTrue(sessions.isNotEmpty())

    @Test fun `events round-trip and validate`() {
        val s = schema("session-event")
        sessions.forEach { sess ->
            lines(File(sess, "events.jsonl")).forEachIndexed { i, e ->
                assertRoundTrip(SessionEvent.serializer(), e, s, "${sess.name}/events.jsonl:${i + 1}")
            }
        }
    }

    @Test fun `unknown event types are kept verbatim`() {
        val raw = json.parseToJsonElement("""{"v":1,"seq":3,"t_mono_ns":5,"boot":1,"type":"ext.fieldcrew.truck_ignition","on":true}""")
        val e = json.decodeFromJsonElement(SessionEvent.serializer(), raw)
        assertTrue(e.body is EventBody.Unknown)
        assertEquals(raw, json.encodeToJsonElement(SessionEvent.serializer(), e))
    }

    @Test fun `trail round-trips and validates`() {
        val s = schema("trail-point")
        sessions.forEach { sess ->
            lines(File(sess, "trail.jsonl")).forEach { assertRoundTrip(TrailPoint.serializer(), it, s, "${sess.name}/trail.jsonl") }
        }
    }

    @Test fun `manifest round-trips and validates`() {
        val s = schema("session-manifest")
        sessions.forEach { sess ->
            assertRoundTrip(SessionManifest.serializer(), json.parseToJsonElement(File(sess, "manifest.json").readText()), s, sess.name)
        }
    }

    @Test fun `session open round-trips, validates and is what its manifest implies`() {
        val s = schema("session-open")
        sessions.forEach { sess ->
            val raw = json.parseToJsonElement(File(sess, "open.json").readText())
            assertRoundTrip(SessionOpen.serializer(), raw, s, "${sess.name}/open.json")
            val manifest = json.decodeFromString(SessionManifest.serializer(), File(sess, "manifest.json").readText())
            assertEquals(json.decodeFromJsonElement(SessionOpen.serializer(), raw), manifest.toOpen(), sess.name)
        }
    }

    @Test fun `draft json round-trips, validates and matches its manifest entry (T5_17)`() {
        val s = schema("draft-transcript")
        sessions.forEach { sess ->
            val file = File(sess, SessionDraft.FILE_NAME)
            assertRoundTrip(SessionDraft.serializer(), json.parseToJsonElement(file.readText()), s, "${sess.name}/draft.json")
            val draft = SessionDraft.decode(file.readBytes())
            assertValid(s, json.parseToJsonElement(String(draft.encode())), "encoded draft")
            assertEquals(draft, SessionDraft.decode(draft.encode()))
            val manifest = json.decodeFromString(SessionManifest.serializer(), File(sess, "manifest.json").readText())
            assertEquals(manifest.engines.draftAsr, draft.engine, sess.name)
            assertEquals(SessionDraft.FILE_NAME, manifest.files.draft?.name)
        }
        val bad = SessionDraft.decode(File(sessions.first(), SessionDraft.FILE_NAME).readBytes()).let {
            it.copy(words = listOf(it.words.first().copy(conf = 1.5)))
        }
        assertTrue(s.validate(mapper.readTree(String(bad.encode()))).isNotEmpty(), "schema must reject conf > 1")
    }

    @Test fun `review fixtures round-trip and validate`() {
        val s = schema("review-bundle")
        val fixtures = File(dir, "fixtures/review-bundle").listFiles { f -> f.extension == "json" }!!
        assertTrue(fixtures.isNotEmpty())
        fixtures.forEach { assertRoundTrip(ReviewBundle.serializer(), json.parseToJsonElement(it.readText()), s, it.name) }
    }

    @Test fun `kotlin knows exactly the schema's event types`() {
        val root = json.parseToJsonElement(File(dir, "session-event.schema.json").readText()).jsonObject
        val schemaTypes = root.getValue("allOf").jsonArray.map {
            it.jsonObject.getValue("if").jsonObject.getValue("properties").jsonObject
                .getValue("type").jsonObject.getValue("const").jsonPrimitive.content
        }.toSet()
        assertEquals(schemaTypes, EventBody.knownTypes)
    }

    @Test fun `one sample of every event type validates`() {
        val s = schema("session-event")
        val samples = EventSamples.all()
        assertEquals(EventBody.knownTypes, samples.map { it.wireType }.toSet(), "add a sample for each type")
        samples.forEachIndexed { i, body ->
            val e = SessionEvent(seq = i.toLong(), tMonoNs = 1_000L + i, boot = 7, body = body)
            val encoded = json.encodeToJsonElement(SessionEvent.serializer(), e)
            assertValid(s, encoded, body.wireType)
            assertEquals(e, json.decodeFromJsonElement(SessionEvent.serializer(), encoded))
        }
    }

    @Test fun `validator rejects a pre-roll over the 2 s cap`() {
        val bad = SessionEvent(0, 1, 1, EventBody.SessionStart("01JF3Z8Q4K7M2N5P8R1S3T6V9W", "01JF3Y0A1B2C3D4E5F6G7H8J9K", Trigger.APP_BUTTON, 0, 0, 2_001))
        val node = mapper.readTree(json.encodeToString(SessionEvent.serializer(), bad))
        assertTrue(schema("session-event").validate(node).isNotEmpty(), "schema must reject pre_roll_ms > 2000")
    }

    @Test fun `the hardened manifest's enc block validates against the schema (T5_7)`() {
        val s = schema("session-manifest")
        val base = json.decodeFromString(SessionManifest.serializer(), File(sessions.first(), "manifest.json").readText())
        val enc = SessionManifest.Enc.of(kid = "x".repeat(43), wrappedDek = "BAbc_-12")
        val encoded = json.encodeToJsonElement(SessionManifest.serializer(), base.copy(enc = enc))
        assertEquals(
            setOf("alg", "kid", "wrapped_dek", "dek_format", "file_format"),
            encoded.jsonObject["enc"]!!.jsonObject.keys,
        )
        assertValid(s, encoded, "manifest with enc")
        assertEquals(enc, json.decodeFromJsonElement(SessionManifest.serializer(), encoded).enc)

        for (bad in listOf(enc.copy(alg = "ECIES"), enc.copy(kid = "short"), enc.copy(wrappedDek = "a+b="), enc.copy(fileFormat = "raw"))) {
            val node = mapper.readTree(json.encodeToString(SessionManifest.serializer(), base.copy(enc = bad)))
            assertTrue(s.validate(node).isNotEmpty(), "schema must reject $bad")
        }
    }
}
