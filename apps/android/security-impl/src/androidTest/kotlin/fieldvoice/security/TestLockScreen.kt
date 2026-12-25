package fieldvoice.security

import android.app.KeyguardManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry

/**
 * A PIN lock screen for emulator tests (T5.6, T5.7). [set] needs a device without a credential and
 * [restore] puts back what it found (no credential; the lock screen disabled if it was), so the
 * developer's emulator is left as it was.
 */
class TestLockScreen(private val ctx: Context) {
    private val km = ctx.getSystemService(KeyguardManager::class.java)
    private var wasDisabled = false

    fun sh(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
    }

    val secure: Boolean get() = km.isDeviceSecure
    val deviceLocked: Boolean get() = km.isDeviceLocked

    fun waitFor(what: String, cond: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 10_000
        while (!cond()) {
            check(SystemClock.elapsedRealtime() < end) { "timed out: $what" }
            SystemClock.sleep(200)
        }
    }

    fun set() {
        wasDisabled = sh("locksettings get-disabled").trim() == "true"
        check(!secure) { "this test needs a device without a lock screen credential; it sets and removes its own PIN" }
        sh("locksettings set-disabled false")
        sh("locksettings set-pin $PIN")
        waitFor("PIN set") { secure }
    }

    fun clear() {
        sh("locksettings clear --old $PIN")
        waitFor("PIN cleared") { !secure }
    }

    /** Screen off: with a PIN the device locks (the power button locks at once). */
    fun lock() {
        sh("input keyevent KEYCODE_SLEEP")
        waitFor("device locked") { deviceLocked }
    }

    /** Screen on and the PIN typed, as a worker would: this is what authenticates. */
    fun unlockWithPin() {
        if (!deviceLocked) lock()
        SystemClock.sleep(1_000)
        sh("input keyevent KEYCODE_WAKEUP")
        SystemClock.sleep(500)
        sh("wm dismiss-keyguard")
        SystemClock.sleep(800)
        sh("input text $PIN")
        sh("input keyevent KEYCODE_ENTER")
        waitFor("keyguard dismissed") { !km.isKeyguardLocked }
    }

    fun restore() {
        if (secure) sh("locksettings clear --old $PIN")
        if (wasDisabled) sh("locksettings set-disabled true")
        sh("input keyevent KEYCODE_WAKEUP")
        sh("wm dismiss-keyguard")
    }

    companion object {
        const val PIN = "1234"
    }
}
