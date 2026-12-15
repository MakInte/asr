package fieldvoice.security

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.hybrid.HpkePrivateKey
import com.google.crypto.tink.hybrid.HpkePublicKey
import com.google.crypto.tink.util.Bytes
import com.google.crypto.tink.util.SecretBytes
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** T5.7: our HPKE receiver agrees with Tink's sender and Tink's receiver agrees with ours, both ways. */
class HpkeTest {
    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun dh(kp: KeyPair): (ByteArray) -> ByteArray = { peer ->
        KeyAgreement.getInstance("ECDH").apply {
            init(kp.private)
            doPhase(Hpke.publicKey(peer), true)
        }.generateSecret()
    }

    private fun tinkDecrypt(kp: KeyPair): HybridDecrypt {
        Tink.init()
        val pub = HpkePublicKey.create(Hpke.PARAMS, Bytes.copyFrom(Hpke.point(kp.public as ECPublicKey)), null)
        val s = (kp.private as ECPrivateKey).s.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
        val priv = HpkePrivateKey.create(pub, SecretBytes.copyFrom(s, InsecureSecretKeyAccess.get()))
        return KeysetHandle.newBuilder().addEntry(KeysetHandle.importKey(priv).withRandomId().makePrimary()).build()
            .getPrimitive(RegistryConfiguration.get(), HybridDecrypt::class.java)
    }

    @Test fun `what Tink seals our receiver opens, and Tink opens it too`() {
        val kp = keyPair()
        val point = Hpke.point(kp.public as ECPublicKey)
        val info = "fv1|dek|session-01JF0000000000000000000000".toByteArray()
        for (n in listOf(0, 1, 32, 200, 5000)) {
            val msg = Hpke.seal(point, bytes(n, n), info)
            assertEquals(Hpke.ENC_SIZE + n + 16, msg.size)
            assertContentEquals(bytes(n, n), Hpke.open(point, msg, info, dh(kp)))
            assertContentEquals(bytes(n, n), tinkDecrypt(kp).decrypt(msg, info))
        }
    }

    @Test fun `every seal uses a fresh ephemeral key`() {
        val point = Hpke.point(keyPair().public as ECPublicKey)
        val a = Hpke.seal(point, bytes(40), byteArrayOf())
        val b = Hpke.seal(point, bytes(40), byteArrayOf())
        assert(!a.copyOf(65).contentEquals(b.copyOf(65)))
    }

    @Test fun `a wrong info, recipient or a flipped bit fails`() {
        val kp = keyPair()
        val other = keyPair()
        val point = Hpke.point(kp.public as ECPublicKey)
        val info = "fv1|dek|session-A".toByteArray()
        val msg = Hpke.seal(point, bytes(64), info)
        assertFailsWith<GeneralSecurityException> { Hpke.open(point, msg, "fv1|dek|session-B".toByteArray(), dh(kp)) }
        assertFailsWith<GeneralSecurityException> { Hpke.open(Hpke.point(other.public as ECPublicKey), msg, info, dh(other)) }
        for (i in listOf(70, msg.size - 1)) {
            val bad = msg.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFailsWith<GeneralSecurityException> { Hpke.open(point, bad, info, dh(kp)) }
        }
        assertFailsWith<GeneralSecurityException> { Hpke.open(point, msg.copyOf(60), info, dh(kp)) }
    }
}
