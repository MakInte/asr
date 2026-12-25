package fieldvoice.security

import fieldvoice.core.security.SecretStore
import java.io.File
import java.security.GeneralSecurityException

/**
 * [SecretStore] over one file per name in [dir], each value AES-GCM-encrypted by the Keystore wrapping
 * key (10 §4.1: "K_wrap wraps refresh token → noBackupFilesDir/auth.enc"). The AAD binds a value to its
 * name, so two secret files can't be swapped. Values are small and read rarely (a refresh token on each
 * refresh), so going to the Keystore for each call is fine.
 *
 * File: `FVS1` ‖ AEAD ciphertext, written atomically (tmp + fsync + rename).
 */
class EncryptedSecretStore(private val dir: File, private val wrapping: WrappingKey) : SecretStore {

    @Synchronized
    override fun get(name: String): String? {
        val f = file(name)
        if (!f.exists()) return null
        val bytes = f.readBytes()
        if (bytes.size < MAGIC.size || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw KeyUnavailableException("secret $name: not an FVS1 file")
        }
        val aead = wrapping.aead(create = false) ?: throw KeyUnavailableException("wrapping key missing: secret $name unreadable")
        return try {
            aead.decrypt(bytes.copyOfRange(MAGIC.size, bytes.size), aad(name)).decodeToString()
        } catch (e: GeneralSecurityException) {
            throw KeyUnavailableException("secret $name can't be decrypted", e)
        }
    }

    @Synchronized
    override fun put(name: String, value: String) {
        val f = file(name)
        val aead = checkNotNull(wrapping.aead(create = true))
        writeAtomically(f, MAGIC + aead.encrypt(value.encodeToByteArray(), aad(name)))
    }

    @Synchronized
    override fun remove(name: String) {
        file(name).delete()
    }

    /** Deletes every stored secret (sign-out with purge, remote wipe). */
    @Synchronized
    fun clear() {
        dir.deleteRecursively()
    }

    private fun file(name: String) = File(dir, SecretStore.checkName(name) + ".enc")

    private fun aad(name: String) = "fv1|secret|$name".toByteArray()

    private companion object {
        val MAGIC = "FVS1".toByteArray()
    }
}
