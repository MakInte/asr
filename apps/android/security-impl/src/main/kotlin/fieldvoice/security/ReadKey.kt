package fieldvoice.security

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import androidx.annotation.RequiresApi
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.UploadRecipient
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/**
 * `K_read` (10 §4.1, §4.3, T5.7): the P-256 agreement key that hardened-mode Session keys are wrapped to.
 * Its public half works any time (wrapping a new key while the phone is locked in a pocket); its private
 * half only while the device is unlocked, so a locked phone can record and upload but not play back.
 */
interface ReadKey {
    /** The public key as an uncompressed P-256 point; made on first use. Works while locked. */
    fun publicKey(): ByteArray

    /** ECDH with [peer] (an uncompressed point): the shared x-coordinate. [KeyLockedException] while locked. */
    fun agree(peer: ByteArray): ByteArray

    fun delete()
}

/**
 * What turns hardened mode on in [TinkKeyProvider]: [read] for the phone and the org's [upload] key for
 * the server. A Session whose key is made while [upload] is null (not enrolled yet) stays baseline.
 */
class HardenedKeys(val read: ReadKey, val upload: () -> UploadRecipient?)

/**
 * Android Keystore `K_read`: `PURPOSE_AGREE_KEY` with `setUnlockedDeviceRequired(true)`. API 35+ only,
 * where the platform bugs with this flag (keys lost when the lock screen is removed, face unlock not
 * re-authorising) are fixed (10 §4.3). TEE, not StrongBox: it is used once per file read, never on the
 * capture path, and StrongBox ECDH support varies.
 */
@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
class KeystoreReadKey(context: Context, user: String = KeystoreWrappingKey.DEFAULT_USER) : ReadKey {
    val alias = "fieldvoice.kread.${KeyScope.checkName(user)}"
    private val keyguard = context.getSystemService(KeyguardManager::class.java)

    @Volatile private var point: ByteArray? = null

    @Synchronized
    override fun publicKey(): ByteArray {
        point?.let { return it }
        val ks = keyStore()
        if (!ks.containsAlias(alias)) generate()
        val pub = ks.getCertificate(alias)?.publicKey as? ECPublicKey ?: throw KeyUnavailableException("K_read has no public key")
        return Hpke.point(pub).also { point = it }
    }

    override fun agree(peer: ByteArray): ByteArray {
        val priv = keyStore().getKey(alias, null) as PrivateKey? ?: throw KeyUnavailableException("K_read is missing")
        return try {
            KeyAgreement.getInstance("ECDH", PROVIDER).run {
                init(priv)
                doPhase(Hpke.publicKey(peer), true)
                generateSecret()
            }
        } catch (e: UserNotAuthenticatedException) {
            throw KeyLockedException("K_read needs the device unlocked", e)
        } catch (e: Exception) {
            // The Keystore reports a locked device through more than one exception type across versions.
            if (keyguard?.isDeviceLocked == true) throw KeyLockedException("K_read needs the device unlocked", e)
            throw KeyUnavailableException("K_read agreement failed", e)
        }
    }

    @Synchronized
    override fun delete() {
        point = null
        keyStore().deleteEntry(alias)
    }

    private fun generate() {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply {
            initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_AGREE_KEY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setUnlockedDeviceRequired(true)
                    .build(),
            )
        }.generateKeyPair()
    }

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"

        /** Hardened mode needs API 35 (10 §4.3); below it nothing changes. */
        val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
    }
}
