package fieldvoice.security

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.core.security.GateKeyResult
import fieldvoice.core.security.GateState
import fieldvoice.core.security.ReadGate
import fieldvoice.core.security.ReadGateConfig
import fieldvoice.core.security.ServerContact
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T5.6 on a real Keystore with a PIN the test sets (and removes afterwards, restoring a disabled lock
 * screen if that's what it found): the gate is closed until the PIN is entered, opens through the
 * keyguard's auth token, closes again after the key's timeout, and a removed lock screen invalidates
 * the key so the gate makes a new one.
 *
 * A new fingerprint can't be enrolled from a test (the emulator's `finger touch` needs the Settings
 * enrolment screen); it raises the same `KeyPermanentlyInvalidatedException` as the lock-screen removal
 * checked here.
 */
@RunWith(AndroidJUnit4::class)
class ReadGateKeyTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val timeoutSec = 3
    private val key = KeystoreGateKey(ctx, timeoutSec)
    private var lockWasDisabled = false

    private fun sh(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
    }

    private fun secure() = ctx.getSystemService(KeyguardManager::class.java).isDeviceSecure

    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 10_000
        while (!cond()) {
            check(SystemClock.elapsedRealtime() < end) { "timed out: $what" }
            SystemClock.sleep(200)
        }
    }

    /** Locks the screen and unlocks it with the PIN, as a worker would: this is what authenticates. */
    private fun unlockWithPin() {
        sh("input keyevent KEYCODE_SLEEP")
        SystemClock.sleep(1_000)
        sh("input keyevent KEYCODE_WAKEUP")
        SystemClock.sleep(500)
        sh("wm dismiss-keyguard")
        SystemClock.sleep(800)
        sh("input text $PIN")
        sh("input keyevent KEYCODE_ENTER")
        val km = ctx.getSystemService(KeyguardManager::class.java)
        waitFor("keyguard dismissed") { !km.isKeyguardLocked }
    }

    @Before
    fun setUp() {
        lockWasDisabled = sh("locksettings get-disabled").trim() == "true"
        check(!secure()) { "this test needs a device without a lock screen credential; it sets and removes its own PIN" }
        key.reset()
        sh("locksettings set-disabled false")
        sh("locksettings set-pin $PIN")
        waitFor("PIN set") { secure() }
    }

    @After
    fun tearDown() {
        key.reset()
        if (secure()) sh("locksettings clear --old $PIN")
        if (lockWasDisabled) sh("locksettings set-disabled true")
        sh("input keyevent KEYCODE_WAKEUP")
        sh("wm dismiss-keyguard")
    }

    @Test
    fun lockedUntilPinThenLockedAgainAfterTimeoutAndInvalidatedWhenLockScreenRemoved() {
        // Setting the PIN verifies it, which counts as an authentication: wait out the key's timeout,
        // after which the key refuses.
        SystemClock.sleep((timeoutSec + 1) * 1_000L)
        assertEquals(GateKeyResult.NEEDS_AUTH, key.open())

        // Through the gate, as the app uses it (idle window = the key's timeout).
        var nowUtc = System.currentTimeMillis()
        val contact = object : ServerContact {
            override fun lastUtcMs() = nowUtc
            override fun record(utcMs: Long) = Unit
        }
        val gate = ReadGate(key, contact, { ReadGateConfig(idleMs = timeoutSec * 1_000L) })
        assertEquals(GateState.NeedsAuth(), gate.state())

        // The PIN opens it.
        unlockWithPin()
        assertEquals(GateKeyResult.OPEN, key.open())
        assertEquals(GateState.Open, gate.state())

        // Locked after the timeout, by the Keystore and the gate alike.
        SystemClock.sleep((timeoutSec + 1) * 1_000L)
        assertEquals(GateKeyResult.NEEDS_AUTH, key.open())
        assertEquals(GateState.NeedsAuth(), gate.state())

        // The PIN opens it again, through the same token.
        unlockWithPin()
        assertEquals(GateState.Open, gate.state())
        gate.lock()

        // Lock screen removed: the key is permanently invalidated (10 §4.5); the gate drops it and,
        // with no lock screen to bind a new key to, reports that.
        sh("locksettings clear --old $PIN")
        waitFor("PIN cleared") { !secure() }
        // Some releases delete the entry outright instead; either way it never opens again.
        val r = key.open()
        assertTrue("$r", r == GateKeyResult.INVALIDATED || r == GateKeyResult.NO_LOCK_SCREEN)
        assertEquals(GateState.NoLockScreen, gate.state())

        // A new PIN: a new key, which needs that PIN before it opens.
        sh("locksettings set-pin $PIN")
        waitFor("PIN set again") { secure() }
        SystemClock.sleep((timeoutSec + 1) * 1_000L)
        assertEquals(GateState.NeedsAuth(), gate.state())
        unlockWithPin()
        assertEquals(GateState.Open, gate.state())
    }

    private companion object {
        const val PIN = "1234"
    }
}
