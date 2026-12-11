package fieldvoice.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * T2.5 on a real Keystore: refresh tokens wrapped by K_wrap survive a "restart" and die with it; the
 * device key is EC P-256, its ES256 signatures verify against the SPKI sent at enrolment, and its
 * attestation chain (when the device gives one) starts with that same key. Own alias and directory.
 */
@RunWith(AndroidJUnit4::class)
class SecretsAndDeviceKeyTest {
    /** JOSE r ‖ s → ASN.1 DER, for the platform verifier. */
    private fun der(jose: ByteArray): ByteArray {
        fun int(b: ByteArray): ByteArray {
            var v = b.dropWhile { it == 0.toByte() }.toByteArray()
            if (v.isEmpty() || v[0] < 0) v = byteArrayOf(0) + v
            return byteArrayOf(2, v.size.toByte()) + v
        }
        val r = int(jose.copyOfRange(0, 32))
        val s = int(jose.copyOfRange(32, 64))
        return byteArrayOf(0x30, (r.size + s.size).toByte()) + r + s
    }

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val user = "instrumented_t25"
    private val dir = File(ctx.noBackupFilesDir, "t25-test")
    private val deviceKey = KeystoreDeviceKey(ctx, alias = "fieldvoice.kdev.test") { "install-0123456789abcdef".toByteArray() }

    @After
    fun tearDown() {
        KeystoreWrappingKey(ctx, user).delete()
        deviceKey.delete()
        dir.deleteRecursively()
    }

    @Test
    fun secretsSurviveARestartAndDieWithTheWrappingKey() {
        EncryptedSecretStore(dir, KeystoreWrappingKey(ctx, user)).put("auth.upload", "refresh-token")
        val again = EncryptedSecretStore(dir, KeystoreWrappingKey(ctx, user))
        assertEquals("refresh-token", again.get("auth.upload"))
        KeystoreWrappingKey(ctx, user).delete()
        try {
            EncryptedSecretStore(dir, KeystoreWrappingKey(ctx, user)).get("auth.upload")
            fail("readable without the wrapping key")
        } catch (_: KeyUnavailableException) {
        }
        again.clear()
        assertNull(EncryptedSecretStore(dir, KeystoreWrappingKey(ctx, user)).get("auth.upload"))
    }

    @Test
    fun deviceKeySignsEs256AndMatchesItsAttestation() {
        val spki = deviceKey.publicKeySpki()
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
        val data = "dpop-proof-input".toByteArray()
        val sig = deviceKey.signEs256(data)
        assertEquals(64, sig.size)
        val ok = Signature.getInstance("SHA256withECDSA").run { initVerify(pub); update(data); verify(der(sig)) }
        assertTrue(ok)
        assertTrue(spki.contentEquals(deviceKey.publicKeySpki())) // stable across calls
        deviceKey.attestationChain().firstOrNull()?.let { leaf ->
            val cert = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(leaf.inputStream())
            assertTrue(cert.publicKey.encoded.contentEquals(spki))
        }
    }
}
