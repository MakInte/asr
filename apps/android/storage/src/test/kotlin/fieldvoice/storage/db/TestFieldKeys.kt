package fieldvoice.storage.db

import fieldvoice.core.security.KeyLockedException
import fieldvoice.security.Hpke
import fieldvoice.security.ReadKey
import fieldvoice.security.SealedFieldCipher
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/**
 * K_read without Android, for the column-sealing tests: the private half refuses while [locked], as
 * `setUnlockedDeviceRequired` does. [cipher] is what one process builds; call it again for a restart.
 */
class TestFieldKeys(var hardened: Boolean = true) {
    var locked = false
    private val kp: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    val read = object : ReadKey {
        override fun publicKey(): ByteArray = Hpke.point(kp.public as ECPublicKey)

        override fun agree(peer: ByteArray): ByteArray {
            if (locked) throw KeyLockedException("locked")
            return KeyAgreement.getInstance("ECDH").run {
                init(kp.private)
                doPhase(Hpke.publicKey(peer), true)
                generateSecret()
            }
        }

        override fun delete() = Unit
    }

    fun cipher() = SealedFieldCipher(read, enabled = { hardened }, deviceLocked = { locked })
}
