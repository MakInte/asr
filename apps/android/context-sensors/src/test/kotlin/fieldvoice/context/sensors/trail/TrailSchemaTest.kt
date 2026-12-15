package fieldvoice.context.sensors.trail

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.context.sensors.trail.TrailConfig.Companion.SECOND
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Every trail line and `location` event the trail produces validates against /schemas. */
class TrailSchemaTest {
    private val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val mapper = ObjectMapper()
    private fun schema(name: String): JsonSchema = factory.getSchema(File(dir, "$name.schema.json").readText())

    private fun assertValid(schema: JsonSchema, line: String) {
        val errors = schema.validate(mapper.readTree(line))
        if (errors.isNotEmpty()) fail("invalid: $errors\n$line")
    }

    /** A trail with every optional field, odd sensor values, mocks, approximate fixes and both tiers. */
    private fun trail(): LocationTrail {
        val trail = LocationTrail()
        for (t in 0L..900L) {
            trail.append(
                LocationFix(
                    tMono = MonoNanos(t * SECOND), boot = 3,
                    lat = 40.0 + t * 1e-5, lon = -105.0 + (t % 7) * 1e-5,
                    provider = LocationProvider.entries[(t % 4).toInt()],
                    accM = if (t % 50 == 0L) Double.NaN else 4.0 + t % 5,
                    altM = if (t % 3 == 0L) null else 1600.0 - t,
                    vAccM = if (t % 11 == 0L) -1.0 else 3.0,
                    speedMps = if (t % 13 == 0L) -0.5 else 1.4,
                    speedAccMps = 0.3,
                    bearingDeg = listOf(359.99999, 360.0, -10.0, 725.0, Double.NaN, 0.0)[(t % 6).toInt()],
                    bearingAccDeg = 5.0,
                    fixUtcMs = 1_765_000_000_000 + t * 1000,
                    approximate = t % 9 == 0L,
                    mock = t % 17 == 0L,
                    mode = if (t > 600) LocationMode.RECORDING else LocationMode.IDLE,
                ),
            )
        }
        trail.compact(TrailInstant(3, MonoNanos(900 * SECOND)))
        return trail
    }

    @Test fun `trail jsonl lines validate`() {
        val s = schema("trail-point")
        val slice = trail().sessionSlice(3, MonoNanos(14 * MINUTE), MonoNanos(15 * MINUTE))
        assertEquals(setOf(TrailTier.RAW, TrailTier.THINNED), slice.points.map { it.tier }.toSet())
        slice.points.forEach { p ->
            val line = FieldVoiceJson.encodeToString(TrailPoint.serializer(), p)
            assertTrue('\n' !in line)
            assertValid(s, line)
            assertEquals(p, FieldVoiceJson.decodeFromString(TrailPoint.serializer(), line))
        }
    }

    @Test fun `location events validate`() {
        val s = schema("session-event")
        trail().snapshot().forEachIndexed { i, p ->
            val e = SessionEvent(seq = i.toLong(), tMonoNs = p.tMonoNs, boot = p.boot, body = p.toLocationEvent())
            assertValid(s, FieldVoiceJson.encodeToString(SessionEvent.serializer(), e))
        }
    }
}
