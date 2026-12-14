package fieldvoice.security

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import fieldvoice.core.security.GateKey
import fieldvoice.core.security.GateKeyResult
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The read gate's key (10 §4.4): Keystore AES-256-GCM `fieldvoice.readgate.<timeout>` bound to user
 * authentication for [timeoutSec] seconds (strong biometric or device credential; API 29 has only the
 * validity duration, which accepts the same two). It wraps 32 random bytes in `noBackupFilesDir/readgate.token`;
 * the gate opens only when the Keystore lets that token be unwrapped (or, the first time, wrapped).
 *
 * Invalidated by a new biometric enrolment (the default; `setInvalidatedByBiometricEnrollment(false)` is
 * deliberately not called) and by removing the lock screen: `KeyPermanentlyInvalidatedException` →
 * [GateKeyResult.INVALIDATED], and the gate [reset]s it (10 §4.5). A different timeout is a different alias,
 * so a changed org setting makes a new key instead of quietly keeping the old timeout.
 */
class KeystoreGateKey(context: Context, private val timeoutSec: Int) : GateKey {
    private val app = context.applicationContext
    private val alias = "$PREFIX$timeoutSec"
    private val tokenFile = File(app.noBackupFilesDir, TOKEN_FILE)

    init {
        require(timeoutSec > 0) { "timeout must be positive" }
    }

    @Synchronized
    override fun open(): GateKeyResult {
        val ks = keyStore()
        dropOtherTimeouts(ks)
        val key = (ks.getKey(alias, null) as SecretKey?) ?: run {
            if (!app.getSystemService(KeyguardManager::class.java).isDeviceSecure) return GateKeyResult.NO_LOCK_SCREEN
            tokenFile.delete()
            try {
                generate()
            } catch (_: GeneralSecurityException) {
                // The lock screen went away between the check and the generation.
                return GateKeyResult.NO_LOCK_SCREEN
            }
        }
        val aead = KeystoreAesGcm(key)
        return try {
            if (tokenFile.exists()) {
                aead.decrypt(tokenFile.readBytes(), AAD)
            } else {
                val token = ByteArray(TOKEN_BYTES).also(SecureRandom()::nextBytes)
                write(aead.encrypt(token, AAD))
            }
            GateKeyResult.OPEN
        } catch (_: UserNotAuthenticatedException) {
            GateKeyResult.NEEDS_AUTH
        } catch (_: KeyPermanentlyInvalidatedException) {
            GateKeyResult.INVALIDATED
        } catch (_: GeneralSecurityException) {
            // A token that doesn't unwrap under a valid key (damaged or from another key): start over.
            GateKeyResult.INVALIDATED
        } catch (_: IOException) {
            GateKeyResult.INVALIDATED
        }
    }

    @Synchronized
    override fun reset() {
        keyStore().deleteEntry(alias)
        tokenFile.delete()
    }

    private fun write(bytes: ByteArray) {
        val tmp = File(tokenFile.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(tokenFile)) throw IOException("rename failed")
    }

    private fun dropOtherTimeouts(ks: KeyStore) {
        ks.aliases().toList().filter { it.startsWith(PREFIX) && it != alias }.forEach {
            ks.deleteEntry(it)
            tokenFile.delete()
        }
    }

    private fun generate(): SecretKey {
        val b = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.setUserAuthenticationParameters(timeoutSec, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
        } else {
            @Suppress("DEPRECATION")
            b.setUserAuthenticationValidityDurationSeconds(timeoutSec)
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KeystoreWrappingKey.PROVIDER)
        gen.init(b.build())
        return gen.generateKey()
    }

    private fun keyStore() = KeyStore.getInstance(KeystoreWrappingKey.PROVIDER).apply { load(null) }

    companion object {
        const val PREFIX = "fieldvoice.readgate."
        const val TOKEN_FILE = "readgate.token"
        private const val TOKEN_BYTES = 32
        private val AAD = "fv-readgate-v1".encodeToByteArray()
    }
}
