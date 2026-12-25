package fieldvoice.security

import android.content.Context
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.google.crypto.tink.Aead
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The top of the key hierarchy (10 §4.1 `K_wrap`): an AEAD whose key never leaves secure hardware.
 * It wraps only small things (the Tink keyset and the database key), a few times per process.
 */
interface WrappingKey {
    /** The AEAD, creating the key if [create] and it doesn't exist yet. Null if absent and not [create]. */
    fun aead(create: Boolean): Aead?

    /** Deletes the key: everything it wrapped becomes unreadable. */
    fun delete()
}

/**
 * Android Keystore AES-256-GCM key `fieldvoice.kwrap.<user>` (10 §4.1): non-exportable, randomized
 * IV, **no user-auth binding and no unlocked-device requirement**, so capture keeps working with the
 * screen locked (the hardened mode of 10 §4.3 is a later, API 35+ addition). StrongBox when the device
 * has it, else TEE (StrongBox can refuse a spec: `StrongBoxUnavailableException`).
 */
class KeystoreWrappingKey(context: Context, user: String = DEFAULT_USER) : WrappingKey {
    val alias = "fieldvoice.kwrap.${KeyScope.checkName(user)}"
    private val strongBox = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    @Volatile private var cached: Aead? = null

    @Synchronized
    override fun aead(create: Boolean): Aead? {
        cached?.let { return it }
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val key = (ks.getKey(alias, null) as SecretKey?) ?: if (create) generate() else return null
        return KeystoreAesGcm(key).also { cached = it }
    }

    @Synchronized
    override fun delete() {
        cached = null
        KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(alias)
    }

    private fun generate(): SecretKey {
        fun spec(sb: Boolean) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setIsStrongBoxBacked(sb)
            .build()
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        if (strongBox) {
            try {
                gen.init(spec(true))
                return gen.generateKey()
            } catch (_: StrongBoxUnavailableException) {
                // fall through to TEE
            }
        }
        gen.init(spec(false))
        return gen.generateKey()
    }

    companion object {
        const val PROVIDER = "AndroidKeyStore"

        /** One user per install until enrolment (T2.5) brings per-user aliases (10 §4.5). */
        const val DEFAULT_USER = "local"
    }
}

/** AES-GCM over a Keystore key: output = 12-byte IV ‖ ciphertext ‖ 16-byte tag. */
internal class KeystoreAesGcm(private val key: SecretKey) : Aead {
    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, key) // Keystore picks the IV (randomized encryption required)
        associatedData?.let(c::updateAAD)
        val iv = c.iv
        check(iv.size == IV_BYTES) { "unexpected IV size ${iv.size}" }
        return iv + c.doFinal(plaintext)
    }

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray {
        if (ciphertext.size < IV_BYTES + TAG_BYTES) throw GeneralSecurityException("ciphertext too short")
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, ciphertext, 0, IV_BYTES))
        associatedData?.let(c::updateAAD)
        return c.doFinal(ciphertext, IV_BYTES, ciphertext.size - IV_BYTES)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
    }
}
