package fieldvoice.core.audio.android

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.MonoNanos

/**
 * The device [MonoClock]: `elapsedRealtimeNanos` (= `TIMEBASE_BOOTTIME`, the clock of
 * `AudioTimestamp` and `Location.getElapsedRealtimeNanos`), `currentTimeMillis`, and
 * `Settings.Global.BOOT_COUNT`.
 *
 * Lives in core-audio (not core-model, which is pure JVM) so capture-sdk can hand the same instance
 * to the location trail (context-sensors) and everything else. The boot count can't change while the
 * process lives, so it's read once; 0 if the setting is missing (schema allows ≥ 0).
 */
class AndroidMonoClock(context: Context) : MonoClock {
    private val boot: Int = try {
        Settings.Global.getInt(context.applicationContext.contentResolver, Settings.Global.BOOT_COUNT)
    } catch (_: Settings.SettingNotFoundException) {
        0
    }

    override fun mono() = MonoNanos(SystemClock.elapsedRealtimeNanos())
    override fun wallMillis() = System.currentTimeMillis()
    override fun bootCount() = boot
}
