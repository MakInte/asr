package fieldvoice.capture.sdk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.StatFs
import androidx.core.content.ContextCompat
import fieldvoice.capture.sdk.runtime.CaptureController
import fieldvoice.core.model.session.ClockChangeKind
import fieldvoice.core.model.session.ThermalStatus
import java.io.File
import java.util.concurrent.Executor

/**
 * The phone's battery, thermal status and clock changes for the life of the capture service (red team:
 * the reducer's battery and thermal guards and its clock-change row had nothing feeding them). Each
 * reading is handed to the capture thread through [post]; the controller drops repeats.
 */
internal class EnvironmentReceivers(
    private val context: Context,
    private val executor: Executor,
    private val post: ((CaptureController) -> Unit) -> Unit,
) {
    private val power = context.getSystemService(PowerManager::class.java)

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val r = batteryReading(i, power?.isPowerSaveMode == true) ?: return
            post { it.battery(r.pct, r.charging, r.powerSave) }
        }
    }

    private val clock = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val kind = when (i.action) {
                Intent.ACTION_TIME_CHANGED -> ClockChangeKind.TIME_SET
                Intent.ACTION_TIMEZONE_CHANGED -> ClockChangeKind.TIMEZONE
                else -> return
            }
            post { it.clockChanged(kind) }
        }
    }

    private val thermal = PowerManager.OnThermalStatusChangedListener { s -> post { it.thermal(thermalStatus(s)) } }

    fun start() {
        // Protected system broadcasts: delivered to a not-exported receiver. ACTION_BATTERY_CHANGED is sticky.
        ContextCompat.registerReceiver(context, battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(
            context, clock,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        power?.let { p ->
            runCatching { p.addThermalStatusListener(executor, thermal) }
            val now = thermalStatus(p.currentThermalStatus)
            post { it.thermal(now) }
        }
    }

    fun stop() {
        runCatching { context.unregisterReceiver(battery) }
        runCatching { context.unregisterReceiver(clock) }
        runCatching { power?.removeThermalStatusListener(thermal) }
    }

    data class BatteryReading(val pct: Int, val charging: Boolean, val powerSave: Boolean)

    companion object {
        /** Level and plug state of an `ACTION_BATTERY_CHANGED`; null when it has no usable level. */
        fun batteryReading(i: Intent, powerSave: Boolean): BatteryReading? {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return null
            val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            return BatteryReading((level * 100 / scale).coerceIn(0, 100), plugged, powerSave)
        }

        fun thermalStatus(s: Int): ThermalStatus = when (s) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalStatus.NONE
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalStatus.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalStatus.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalStatus.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL -> ThermalStatus.CRITICAL
            PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalStatus.EMERGENCY
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalStatus.SHUTDOWN
            else -> if (s > PowerManager.THERMAL_STATUS_SHUTDOWN) ThermalStatus.SHUTDOWN else ThermalStatus.NONE
        }

        /** Free bytes on the volume that holds [dir], or null if it can't be read. */
        fun freeBytes(dir: File): Long? = runCatching {
            val existing = generateSequence(dir.absoluteFile) { it.parentFile }.first { it.exists() }
            StatFs(existing.path).availableBytes
        }.getOrNull()
    }
}
