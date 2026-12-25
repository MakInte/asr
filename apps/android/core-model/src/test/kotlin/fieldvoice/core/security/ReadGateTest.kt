package fieldvoice.core.security

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * A fake Keystore key with a timeout: [authenticate] stands for the user entering the PIN; the key
 * refuses once [timeoutMs] has passed since then, and [invalidate] stands for a new fingerprint.
 */
private class FakeGateKey(var timeoutMs: Long, private val now: () -> Long) : GateKey {
    var exists = false
    var invalidated = false
    var secure = true
    var authAt: Long? = null
    var opens = 0
    var resets = 0

    fun authenticate() { authAt = now() }

    fun invalidate() { invalidated = true }

    override fun open(): GateKeyResult {
        opens++
        if (!secure) return if (exists) GateKeyResult.INVALIDATED else GateKeyResult.NO_LOCK_SCREEN
        if (!exists) exists = true
        if (invalidated) return GateKeyResult.INVALIDATED
        val at = authAt ?: return GateKeyResult.NEEDS_AUTH
        return if (now() - at <= timeoutMs) GateKeyResult.OPEN else GateKeyResult.NEEDS_AUTH
    }

    override fun reset() {
        resets++
        exists = false
        invalidated = false
        authAt = null
    }
}

/** Records like [FileServerContact]: the server's time when given, with the clocks read at that moment. */
private class MemoryContact(var last: Contact?, private val elapsed: () -> Long?, private val boot: () -> Int?) : ServerContact {
    override fun last() = last
    override fun record(serverUtcMs: Long?, localUtcMs: Long) { last = Contact(serverUtcMs ?: localUtcMs, elapsed(), boot()) }
}

class ReadGateTest {
    private var mono = 1_000_000L
    private var utc = 1_800_000_000_000L
    /** `elapsedRealtime`: never goes back within a boot, starts again at a reboot. */
    private var elapsed = 50_000L
    private var boot = 3
    private val cfg = ReadGateConfig()
    private val key = FakeGateKey(cfg.idleMs) { mono }
    private val contact = MemoryContact(Contact(utc, elapsed, boot), { elapsed }, { boot })
    private val gate = ReadGate(key, contact, { cfg }, { utc }, { mono }, { elapsed }, { boot })

    private fun advance(ms: Long) { mono += ms; utc += ms; elapsed += ms }

    private fun reboot() { boot++; elapsed = 10_000L; mono = 10_000L }

    private fun record() = contact.record(serverUtcMs = null, localUtcMs = utc)

    @Test
    fun `closed until the user authenticates, then open`() {
        assertEquals(GateState.NeedsAuth(), gate.state())
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `locks after the idle timeout and opens again only through the key`() {
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
        advance(cfg.idleMs - 1)
        assertEquals(GateState.Open, gate.state())
        advance(2)
        assertEquals(GateState.NeedsAuth(), gate.state())
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `use keeps the gate open past the key's own timeout`() {
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
        repeat(4) {
            advance(cfg.idleMs - 1_000)
            gate.touch()
            assertEquals(GateState.Open, gate.state())
        }
        val opens = key.opens
        advance(cfg.idleMs + 1)
        // The window ran out, so the Keystore decides, and its timeout passed long ago.
        assertEquals(GateState.NeedsAuth(), gate.state())
        assertEquals(opens + 1, key.opens)
    }

    @Test
    fun `touch after the window ran out doesn't reopen`() {
        key.authenticate()
        gate.state()
        advance(cfg.idleMs + 1)
        gate.touch()
        key.timeoutMs = Long.MAX_VALUE / 4 // even a key that would still open isn't consulted by touch
        key.authAt = null
        assertEquals(GateState.NeedsAuth(), gate.state())
    }

    @Test
    fun `a stored boolean doesn't open it - the key is asked every time the window is closed`() {
        assertEquals(GateState.NeedsAuth(), gate.state())
        assertEquals(GateState.NeedsAuth(), gate.state())
        assertEquals(2, key.opens)
    }

    @Test
    fun `lock closes at once`() {
        key.authenticate()
        gate.state()
        gate.lock()
        key.authAt = null
        assertEquals(GateState.NeedsAuth(), gate.state())
    }

    @Test
    fun `an invalidated key (new fingerprint) is replaced and needs the credential`() {
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
        advance(cfg.idleMs + 1)
        key.invalidate()
        assertEquals(GateState.NeedsAuth(reenrolled = true), gate.state())
        assertEquals(1, key.resets)
        // The PIN opens the new key; the old one is never used again.
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `lock screen removed - no gate until one is set`() {
        key.authenticate()
        gate.state()
        advance(cfg.idleMs + 1)
        key.secure = false
        assertEquals(GateState.NoLockScreen, gate.state())
        key.secure = true
        assertEquals(GateState.NeedsAuth(), gate.state())
    }

    @Test
    fun `seven days without server contact locks even an authenticated user, until contact`() {
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
        advance(7 * ReadGateConfig.DAY_MS + 1)
        key.authenticate()
        val offline = gate.state()
        assertEquals(GateState.Offline(7 * ReadGateConfig.DAY_MS + 1), offline)
        key.authenticate() // the PIN alone doesn't help
        assertEquals(GateState.Offline(7 * ReadGateConfig.DAY_MS + 1), gate.state())
        record() // a request with a credential succeeded
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `the offline lock clears the open window too`() {
        key.authenticate()
        gate.state()
        advance(8 * ReadGateConfig.DAY_MS)
        gate.state()
        record()
        key.authAt = null
        assertEquals(GateState.NeedsAuth(), gate.state())
    }

    @Test
    fun `a phone that never reached the server isn't offline-locked`() {
        contact.last = null
        utc += 30 * ReadGateConfig.DAY_MS
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `config bounds`() {
        assertFailsWith<IllegalArgumentException> { ReadGateConfig(idleMs = 0) }
        assertFailsWith<IllegalArgumentException> { ReadGateConfig(idleMs = 2 * 60 * 60_000L) }
        assertFailsWith<IllegalArgumentException> { ReadGateConfig(offlineLockMs = 60_000L) }
        assertEquals(300, ReadGateConfig().keyTimeoutSec)
    }

    @Test
    fun `moving the wall clock back doesn't reopen it - time offline counts on elapsedRealtime`() {
        key.authenticate()
        advance(8 * ReadGateConfig.DAY_MS)
        utc -= 8 * ReadGateConfig.DAY_MS // the worker sets the date back to the day of the last contact
        key.authenticate()
        assertEquals(GateState.Offline(8 * ReadGateConfig.DAY_MS), gate.state())
    }

    @Test
    fun `after a reboot a wall clock earlier than the contact fails closed until the next contact`() {
        advance(ReadGateConfig.DAY_MS)
        reboot()
        utc -= 2 * ReadGateConfig.DAY_MS // a day before the contact
        key.authenticate()
        assertEquals(GateState.Offline(Long.MAX_VALUE), gate.state())
        record()
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `after a reboot the wall clock counts, within a few minutes' skew of the server`() {
        advance(3 * ReadGateConfig.DAY_MS)
        reboot()
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
        advance(4 * ReadGateConfig.DAY_MS + 1)
        key.authenticate()
        assertEquals(GateState.Offline(7 * ReadGateConfig.DAY_MS + 1), gate.state())

        // The phone's clock is a minute behind the server's Date: not a moved-back clock.
        contact.record(serverUtcMs = utc + 60_000, localUtcMs = utc)
        reboot()
        key.authenticate()
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `a contact made with the clock moved ahead is stamped with the server's Date, so it can't buy offline time`() {
        val serverNow = utc
        utc += 365 * ReadGateConfig.DAY_MS // moved a year ahead, then online once
        contact.record(serverUtcMs = serverNow, localUtcMs = utc)
        utc = serverNow // clock set right, rebooted, then offline for 8 days
        reboot()
        utc += 8 * ReadGateConfig.DAY_MS
        key.authenticate()
        assertEquals(GateState.Offline(8 * ReadGateConfig.DAY_MS), gate.state())
    }

    @Test
    fun `without a Date header a contact stamped in the future fails closed after a reboot`() {
        utc += 365 * ReadGateConfig.DAY_MS
        record() // no Date: the phone's (moved) clock is all there is
        utc -= 365 * ReadGateConfig.DAY_MS
        reboot()
        key.authenticate()
        assertEquals(GateState.Offline(Long.MAX_VALUE), gate.state())
    }

    @Test
    fun `server contact file survives a new instance, keeps the clocks, and reads the old format`() {
        val dir = Files.createTempDirectory("contact").toFile()
        val f = java.io.File(dir, "contact")
        assertNull(FileServerContact(f).last())
        FileServerContact(f, { 1234L }, { 7 }).record(serverUtcMs = 500, localUtcMs = 900)
        assertEquals(Contact(500, 1234, 7), FileServerContact(f).last())
        FileServerContact(f).record(serverUtcMs = null, localUtcMs = 400) // the latest contact wins
        assertEquals(Contact(400), FileServerContact(f).last())
        f.writeText("1700000000000")
        assertEquals(1_700_000_000_000L, FileServerContact(f).lastUtcMs())
        dir.deleteRecursively()
    }
}
