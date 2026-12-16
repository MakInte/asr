package fieldvoice.security

import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.PlaintextFieldCipher
import fieldvoice.core.security.SealedFieldException
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Red team: hardened mode seals the database's content columns to K_read. */
class SealedFieldCipherTest {
    private val read = MemoryReadKey()
    private var hardened = true

    /** A new cipher over the same K_read: what a process restart sees. */
    private fun cipher() = SealedFieldCipher(read, enabled = { hardened }, deviceLocked = { read.locked })

    private val text = "Gas smell at 12 Elm St, north side of the house".toByteArray()
    private val aad = "fv1|db|report|R1|payloadJson".toByteArray()

    @Test fun `a sealed value round-trips and holds no plaintext`() {
        val c = cipher()
        val sealed = c.seal(text, aad)
        assertContentEquals(text, c.open(sealed, aad))
        assertFalse(sealed.toString(Charsets.ISO_8859_1).contains("Elm St"), "plaintext in the sealed value")
        // a fresh nonce per value: the same text seals differently
        assertFalse(sealed.contentEquals(c.seal(text, aad)))
        // and a restarted process reads it with K_read while unlocked
        assertContentEquals(text, cipher().open(sealed, aad))
    }

    @Test fun `sealing works while locked, and the same process reads what it wrote`() {
        read.locked = true
        val c = cipher()
        val sealed = c.seal(text, aad)
        assertContentEquals(text, c.open(sealed, aad))
        assertEquals(0, read.agreements, "no private-key use on the write path")
    }

    @Test fun `a value from an earlier process stays closed while locked`() {
        val sealed = cipher().seal(text, aad)
        read.locked = true
        val later = cipher()
        assertFailsWith<KeyLockedException> { later.open(sealed, aad) }
        read.locked = false
        assertContentEquals(text, later.open(sealed, aad))
    }

    @Test fun `a key opened with K_read is dropped when the device locks again`() {
        val sealed = cipher().seal(text, aad)
        val later = cipher()
        later.open(sealed, aad)
        later.open(sealed, aad)
        assertEquals(1, read.agreements, "opened once while unlocked")
        read.locked = true
        assertFailsWith<KeyLockedException> { later.open(sealed, aad) }
    }

    @Test fun `a changed byte, another row's AAD or a swapped key all fail`() {
        val c = cipher()
        val sealed = c.seal(text, aad)
        for (i in listOf(sealed.size - 1, sealed.size - 20, 6 + 113 + 1)) {
            val t = sealed.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFailsWith<SealedFieldException>("byte $i") { c.open(t, aad) }
        }
        assertFailsWith<SealedFieldException> { c.open(sealed, "fv1|db|report|R2|payloadJson".toByteArray()) }
        // the sealed field key of another process in this value's header
        val other = cipher().seal(text, aad)
        val swapped = other.copyOfRange(0, 6 + 113) + sealed.copyOfRange(6 + 113, sealed.size)
        assertFailsWith<SealedFieldException> { cipher().open(swapped, aad) }
        // a tampered sealed key fails with K_read too
        val badKey = sealed.copyOf().also { it[6 + 70] = (it[6 + 70].toInt() xor 1).toByte() }
        assertFailsWith<SealedFieldException> { cipher().open(badKey, aad) }
        assertFailsWith<SealedFieldException> { c.open(sealed.copyOf(20), aad) }
        assertFailsWith<SealedFieldException> { c.open("{\"not\":1}".toByteArray(), aad) }
    }

    @Test fun `with K_read replaced (a wipe) old values never open`() {
        val sealed = cipher().seal(text, aad)
        read.delete()
        assertFailsWith<SealedFieldException> { cipher().open(sealed, aad) }
    }

    @Test fun `baseline mode seals nothing, and hardened mode latches on`() {
        hardened = false
        val c = cipher()
        assertFalse(c.sealing())
        assertFalse(PlaintextFieldCipher.sealing())
        assertFailsWith<SealedFieldException> { PlaintextFieldCipher.open(cipher().seal(text, aad), aad) }
        hardened = true
        assertTrue(c.sealing())
        hardened = false
        assertTrue(c.sealing(), "a pin that can't be read for a moment doesn't turn sealing off")
    }
}
