package fieldvoice.capture.sdk

import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import fieldvoice.core.model.session.ThermalStatus
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The Android side of the environment guards: what the receivers make of the system's readings. */
@RunWith(RobolectricTestRunner::class)
class EnvironmentReceiversTest {
    private fun battery(level: Int, scale: Int, plugged: Int) = Intent(Intent.ACTION_BATTERY_CHANGED)
        .putExtra(BatteryManager.EXTRA_LEVEL, level)
        .putExtra(BatteryManager.EXTRA_SCALE, scale)
        .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)

    @Test fun `battery level is a percentage of the scale, any plug counts as charging`() {
        assertEquals(EnvironmentReceivers.BatteryReading(3, false, false), EnvironmentReceivers.batteryReading(battery(6, 200, 0), false))
        assertEquals(EnvironmentReceivers.BatteryReading(100, true, true), EnvironmentReceivers.batteryReading(battery(100, 100, BatteryManager.BATTERY_PLUGGED_USB), true))
        assertNull(EnvironmentReceivers.batteryReading(Intent(Intent.ACTION_BATTERY_CHANGED), false))
    }

    @Test fun `thermal statuses map one to one`() {
        assertEquals(ThermalStatus.NONE, EnvironmentReceivers.thermalStatus(PowerManager.THERMAL_STATUS_NONE))
        assertEquals(ThermalStatus.CRITICAL, EnvironmentReceivers.thermalStatus(PowerManager.THERMAL_STATUS_CRITICAL))
        assertEquals(ThermalStatus.EMERGENCY, EnvironmentReceivers.thermalStatus(PowerManager.THERMAL_STATUS_EMERGENCY))
        assertEquals(ThermalStatus.SHUTDOWN, EnvironmentReceivers.thermalStatus(PowerManager.THERMAL_STATUS_SHUTDOWN))
    }

    @Test fun `free space is read from the nearest existing folder`() {
        val dir = java.nio.file.Files.createTempDirectory("fv").toFile()
        assert((EnvironmentReceivers.freeBytes(java.io.File(dir, "not/yet/made")) ?: -1) >= 0)
        dir.deleteRecursively()
    }
}
