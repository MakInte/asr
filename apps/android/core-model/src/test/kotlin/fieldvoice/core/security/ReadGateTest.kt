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

private class MemoryContact(var last: Long? = null) : ServerContact {
    override fun lastUtcMs() = last
    override fun record(utcMs: Long) { last = utcMs }
}

class ReadGateTest {
    private var mono = 1_000_000L
    private var utc = 1_800_000_000_000L
    private val cfg = ReadGateConfig()
    private val key = FakeGateKey(cfg.idleMs) { mono }
    private val contact = MemoryContact(utc)
    private val gate = ReadGate(key, contact, { cfg }, { utc }, { mono })

    private fun advance(ms: Long) { mono += ms; utc += ms }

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
        utc += 7 * ReadGateConfig.DAY_MS + 1
        val offline = gate.state()
        assertEquals(GateState.Offline(7 * ReadGateConfig.DAY_MS + 1), offline)
        key.authenticate() // the PIN alone doesn't help
        assertEquals(GateState.Offline(7 * ReadGateConfig.DAY_MS + 1), gate.state())
        contact.record(utc) // a request with a credential succeeded
        assertEquals(GateState.Open, gate.state())
    }

    @Test
    fun `the offline lock clears the open window too`() {
        key.authenticate()
        gate.state()
        utc += 8 * ReadGateConfig.DAY_MS
        gate.state()
        contact.record(utc)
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
    fun `server contact file survives a new instance and only moves forward`() {
        val dir = Files.createTempDirectory("contact").toFile()
        val f = java.io.File(dir, "contact")
        assertNull(FileServerContact(f).lastUtcMs())
        FileServerContact(f).record(500)
        FileServerContact(f).record(400)
        assertEquals(500, FileServerContact(f).lastUtcMs())
        dir.deleteRecursively()
    }
}
