package fieldvoice.capture.sdk.runtime

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import fieldvoice.core.telemetry.MetricAttr
import fieldvoice.core.telemetry.Metrics
import fieldvoice.core.telemetry.PhoneMetric

/** The battery level now, and whether a charger is plugged in; null when the system doesn't say. */
interface BatteryGauge {
    fun levelPercent(): Int?
    fun plugged(): Boolean?

    object None : BatteryGauge {
        override fun levelPercent(): Int? = null
        override fun plugged(): Boolean? = null
    }
}

/** The sticky `ACTION_BATTERY_CHANGED` broadcast: no receiver is registered, nothing is kept. */
class AndroidBatteryGauge(private val context: Context) : BatteryGauge {
    private fun sticky(): Intent? = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()

    override fun levelPercent(): Int? {
        val i = sticky() ?: return null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level < 0 || scale <= 0) null else level * 100 / scale
    }

    override fun plugged(): Boolean? = sticky()?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 }
}

/**
 * Battery % per shift (T5.18, 07 §7): the level when the shift starts and when it ends normally, and the
 * shift's length. A shift cut short by a process death is never measured (its end is unknown). `charged`
 * marks a shift whose drop understates use: on a charger at the end, or the level rose.
 */
class ShiftBattery(private val gauge: BatteryGauge, private val metrics: Metrics) {
    private var startLevel: Int? = null
    private var startMonoNs: Long? = null

    fun opened(monoNs: Long) {
        startLevel = gauge.levelPercent()
        startMonoNs = monoNs
    }

    fun closed(monoNs: Long) {
        val started = startMonoNs ?: return
        val from = startLevel
        startLevel = null
        startMonoNs = null
        metrics.record(PhoneMetric.SHIFT_DURATION, (monoNs - started).coerceAtLeast(0) / 60_000_000_000.0, emptyMap())
        val to = gauge.levelPercent() ?: return
        if (from == null) return
        val charged = gauge.plugged() == true || to > from
        metrics.record(PhoneMetric.SHIFT_BATTERY_USED, (from - to).coerceAtLeast(0).toDouble(), mapOf(MetricAttr.CHARGED to charged))
    }
}
