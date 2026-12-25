package fieldvoice.capture.sdk.runtime

import fieldvoice.core.telemetry.Metrics
import fieldvoice.core.telemetry.PhoneMetric
import org.junit.Test
import kotlin.test.assertEquals

/** T5.18: battery % per shift, and the shift's length. */
class ShiftBatteryTest {
    private class Gauge(var level: Int?, var plugged: Boolean? = false) : BatteryGauge {
        override fun levelPercent() = level
        override fun plugged() = plugged
    }

    private val recorded = mutableListOf<Triple<PhoneMetric, Double, Map<String, Boolean>>>()
    private val metrics = Metrics { m, v, a -> recorded += Triple(m, v, a) }
    private val hour = 3_600_000_000_000L

    @Test fun `a normal shift records the drop and its length`() {
        val g = Gauge(87)
        val b = ShiftBattery(g, metrics)
        b.opened(1_000)
        g.level = 76
        b.closed(1_000 + 8 * hour + 32 * 60_000_000_000L)
        assertEquals(
            listOf(
                Triple(PhoneMetric.SHIFT_DURATION, 512.0, emptyMap()),
                Triple(PhoneMetric.SHIFT_BATTERY_USED, 11.0, mapOf("charged" to false)),
            ),
            recorded,
        )
    }

    @Test fun `a charger at the end, or a level that rose, marks the shift charged`() {
        val g = Gauge(50, plugged = true)
        val b = ShiftBattery(g, metrics)
        b.opened(0); g.level = 45; b.closed(hour)
        g.plugged = false
        b.opened(0); g.level = 60; b.closed(hour)
        assertEquals(
            listOf(Triple(PhoneMetric.SHIFT_BATTERY_USED, 5.0, mapOf("charged" to true)), Triple(PhoneMetric.SHIFT_BATTERY_USED, 0.0, mapOf("charged" to true))),
            recorded.filter { it.first == PhoneMetric.SHIFT_BATTERY_USED },
        )
    }

    @Test fun `without a level only the length is recorded, without a start nothing`() {
        val b = ShiftBattery(Gauge(null), metrics)
        b.closed(hour)
        assertEquals(emptyList(), recorded)
        b.opened(0); b.closed(hour)
        assertEquals(listOf(PhoneMetric.SHIFT_DURATION), recorded.map { it.first })
        b.closed(2 * hour)
        assertEquals(1, recorded.size, "one close per open")
    }
}
