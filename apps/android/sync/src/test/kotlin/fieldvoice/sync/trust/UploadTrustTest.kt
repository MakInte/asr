package fieldvoice.sync.trust

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.security.MemorySecretStore
import fieldvoice.sync.api.ChunkDigest
import fieldvoice.sync.api.FinalizeReceipt
import fieldvoice.sync.api.SignedReceipt
import fieldvoice.sync.auth.SoftDeviceKey
import fieldvoice.sync.photos.PhotoKind
import fieldvoice.sync.photos.PhotoManifest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Signed manifest and signed receipt, phone side (plan 13 T5.4). */
class UploadTrustTest {
    private val manifest = FieldVoiceJson.decodeFromString(
        SessionManifest.serializer(),
        File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"), "examples")
            .listFiles()!!.first { it.name.startsWith("session-") }.resolve("manifest.json").readText(),
    )
    private val fields = SignedReceipt(manifest.sessionId, listOf(ChunkDigest(1, "a".repeat(64))), manifestSha256(manifest), "2026-12-14T12:00:00Z")
    private val org = OrgKeyFixture()

    private fun receipt(signer: OrgKeyFixture = org, endorsements: List<String> = emptyList(), payload: SignedReceipt = fields) =
        FinalizeReceipt(fields.sessionId, fields.chunks, fields.manifestSha256, fields.storedAt, signer.signReceipt(payload), endorsements)

    @Test fun `the manifest signature is a detached ES256 JWS by the device key over the JCS bytes`() {
        val key = SoftDeviceKey()
        val jws = DeviceUploadTrust(key, TestTrust.pinned(org)).signManifest(manifest)
        val (h, p, s) = jws.split('.')
        assertEquals("", p, "detached")
        val payload = Jose.verify("$h.${Jose.b64(manifestJcs(manifest))}.$s", jwkOf(key.pair.public), DeviceUploadTrust.MANIFEST_TYP)
        assertTrue(payload.contentEquals(manifestJcs(manifest)))
        // What the API hashes: JCS of the manifest JSON exactly as the request carries it.
        assertTrue(manifestJcs(manifest).contentEquals(fieldvoice.core.model.Jcs.canonicalize(FieldVoiceJson.encodeToJsonElement(SessionManifest.serializer(), manifest))))
    }

    @Test fun `a photo manifest is signed with its own typ, so neither signature passes for the other`() {
        val key = SoftDeviceKey()
        val trust = DeviceUploadTrust(key, TestTrust.pinned(org))
        val m = PhotoManifest(
            "01JF3Z8Q4K7M2N5P8R1S3T6V9W", "00000000-0000-4000-8000-000000000001", "a".repeat(64), 1234, PhotoManifest.JPEG,
            1_766_318_400_000, 41.881, -87.63, 4.5, PhotoKind.AFTER, flagId = "flt_" + "c".repeat(32),
        )
        val (h, p, s) = trust.signPhotoManifest(m.jcs()).split('.')
        assertEquals("", p, "detached")
        val attached = "$h.${Jose.b64(m.jcs())}.$s"
        assertTrue(Jose.verify(attached, jwkOf(key.pair.public), DeviceUploadTrust.PHOTO_TYP).contentEquals(m.jcs()))
        assertFailsWith<JoseException> { Jose.verify(attached, jwkOf(key.pair.public), DeviceUploadTrust.MANIFEST_TYP) }
    }

    @Test fun `a receipt signed by the pinned key verifies, and only its signed payload counts`() {
        val v = DeviceUploadTrust(SoftDeviceKey(), TestTrust.pinned(org)).verifyReceipt(receipt().copy(manifestSha256 = "0".repeat(64)))
        assertEquals(ReceiptVerdict.Verified(fields), v)
    }

    @Test fun `a receipt signed by any other key is rejected`() {
        val trust = DeviceUploadTrust(SoftDeviceKey(), TestTrust.pinned(org))
        assertIs<ReceiptVerdict.Rejected>(trust.verifyReceipt(receipt(signer = OrgKeyFixture())))
        assertIs<ReceiptVerdict.Rejected>(trust.verifyReceipt(receipt().copy(jws = null)))
        assertIs<ReceiptVerdict.Rejected>(DeviceUploadTrust(SoftDeviceKey(), ReceiptKeyPins(MemorySecretStore())).verifyReceipt(receipt()))
    }

    @Test fun `a tampered receipt is rejected`() {
        val (h, _, s) = receipt().jws!!.split('.')
        val forged = fields.copy(chunks = listOf(ChunkDigest(1, "b".repeat(64))))
        val body = Jose.b64(fieldvoice.core.model.Jcs.canonicalize(FieldVoiceJson.encodeToJsonElement(SignedReceipt.serializer(), forged)))
        val v = DeviceUploadTrust(SoftDeviceKey(), TestTrust.pinned(org)).verifyReceipt(receipt().copy(jws = "$h.$body.$s"))
        assertIs<ReceiptVerdict.Rejected>(v)
    }

    @Test fun `a rotation is followed only through endorsements from the pinned key`() {
        val v2 = OrgKeyFixture()
        val v3 = OrgKeyFixture()
        val chain = listOf(org.endorse(v2, 2), v2.endorse(v3, 3))
        val pins = TestTrust.pinned(org)
        val trust = DeviceUploadTrust(SoftDeviceKey(), pins)

        assertIs<ReceiptVerdict.Rejected>(trust.verifyReceipt(receipt(signer = v3)), "no endorsements sent")
        assertEquals(ReceiptVerdict.Verified(fields), trust.verifyReceipt(receipt(signer = v3, endorsements = chain)))
        assertEquals(listOf(org.kid, v2.kid, v3.kid), pins.pinned().map { it.kid })
        // Old receipts still verify, and the new key now does without the chain.
        assertEquals(ReceiptVerdict.Verified(fields), trust.verifyReceipt(receipt(signer = org)))
        assertEquals(ReceiptVerdict.Verified(fields), trust.verifyReceipt(receipt(signer = v3)))

        // A key endorsed by an unpinned key is never reached, nor one endorsed by itself.
        val rogue = OrgKeyFixture()
        val other = DeviceUploadTrust(SoftDeviceKey(), TestTrust.pinned(org))
        assertIs<ReceiptVerdict.Rejected>(other.verifyReceipt(receipt(signer = rogue, endorsements = listOf(v2.endorse(rogue, 2)))))
        assertIs<ReceiptVerdict.Rejected>(other.verifyReceipt(receipt(signer = rogue, endorsements = listOf(rogue.endorse(rogue, 2)))))
    }

    @Test fun `enrolment pins once and never replaces the pinned key`() {
        val pins = ReceiptKeyPins(MemorySecretStore())
        assertFalse(pins.pinAtEnrolment(org.receiptKey.copy(kid = "not-the-thumbprint")))
        assertTrue(pins.pinAtEnrolment(org.receiptKey))
        assertTrue(pins.pinAtEnrolment(org.receiptKey), "the same key again")
        assertFalse(pins.pinAtEnrolment(OrgKeyFixture().receiptKey), "another key needs an endorsement")
        assertEquals(listOf(org.kid), pins.pinned().map { it.kid })
        pins.clear()
        assertEquals(emptyList(), pins.pinned())
    }
}
