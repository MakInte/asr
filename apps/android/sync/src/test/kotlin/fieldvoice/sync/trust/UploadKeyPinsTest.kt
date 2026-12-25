package fieldvoice.sync.trust

import fieldvoice.core.security.MemorySecretStore
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** T5.7: the org upload key is taken only through the receipt key this install pinned. */
class UploadKeyPinsTest {
    private val org = OrgKeyFixture()
    private val receipts = ReceiptKeyPins(MemorySecretStore()).also { it.pinAtEnrolment(org.receiptKey) }
    private val pins = UploadKeyPins(MemorySecretStore(), receipts)

    @Test fun `a key the pinned receipt key signed is pinned as an HPKE recipient`() {
        val up = org.uploadKey()
        assertNull(pins.current())
        assertNull(pins.pin(up))
        val r = assertNotNull(pins.current())
        assertEquals(up.kid, r.kid)
        assertContentEquals(byteArrayOf(4) + Jose.unb64(up.jwk.x) + Jose.unb64(up.jwk.y), r.publicKey)
    }

    @Test fun `a key signed by any other key is refused and the old pin stays`() {
        val good = org.uploadKey()
        pins.pin(good)
        val forged = OrgKeyFixture().uploadKey()
        assertNotNull(pins.pin(forged))
        assertEquals(good.kid, pins.current()?.kid)
    }

    @Test fun `a statement about another key, another alg or a wrong kid is refused`() {
        val up = org.uploadKey()
        val other = OrgKeyFixture().jwk
        assertNotNull(pins.pin(up.copy(jws = org.signUploadKey(other.thumbprint(), other))))
        assertNotNull(pins.pin(up.copy(alg = "ECIES", jws = org.signUploadKey(up.kid, up.jwk, "ECIES"))))
        assertNotNull(pins.pin(up.copy(jws = org.signUploadKey(up.kid, up.jwk, "ECIES"))))
        assertNotNull(pins.pin(up.copy(kid = other.thumbprint())))
        assertNull(pins.current())
    }

    @Test fun `after a receipt key rotation the new signer is reached only through its endorsement`() {
        val next = OrgKeyFixture()
        val endorsement = org.endorse(next, 2)
        assertNotNull(pins.pin(next.uploadKey()), "no endorsement: unknown signer")
        val up = next.uploadKey(listOf(endorsement))
        assertNull(pins.pin(up))
        assertEquals(up.kid, pins.current()?.kid)
        assertEquals(listOf(org.kid, next.kid), receipts.pinned().map { it.kid }) // and the rotation is followed
    }

    @Test fun `a newer signed key replaces the old one, and clear forgets it`() {
        pins.pin(org.uploadKey())
        val newer = org.uploadKey()
        assertNull(pins.pin(newer))
        assertEquals(newer.kid, pins.current()?.kid)
        pins.clear()
        assertNull(pins.current())
    }
}
