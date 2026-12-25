package fieldvoice.security

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.security.GateKeyResult
import fieldvoice.core.security.GateState
import fieldvoice.core.security.ReadGate
import fieldvoice.core.security.ReadGateConfig
import fieldvoice.core.security.Contact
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
    private val screen = TestLockScreen(ctx)

    private fun unlockWithPin() = screen.unlockWithPin()

    @Before
    fun setUp() {
        key.reset()
        screen.set()
    }

    @After
    fun tearDown() {
        key.reset()
        screen.restore()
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
            override fun last() = Contact(nowUtc)
            override fun record(serverUtcMs: Long?, localUtcMs: Long) = Unit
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
        screen.clear()
        // Some releases delete the entry outright instead; either way it never opens again.
        val r = key.open()
        assertTrue("$r", r == GateKeyResult.INVALIDATED || r == GateKeyResult.NO_LOCK_SCREEN)
        assertEquals(GateState.NoLockScreen, gate.state())

        // A new PIN: a new key, which needs that PIN before it opens.
        screen.sh("locksettings set-pin ${TestLockScreen.PIN}")
        screen.waitFor("PIN set again") { screen.secure }
        SystemClock.sleep((timeoutSec + 1) * 1_000L)
        assertEquals(GateState.NeedsAuth(), gate.state())
        unlockWithPin()
        assertEquals(GateState.Open, gate.state())
    }
}
