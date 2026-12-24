package fieldvoice.security

import android.os.Build
import android.content.Context
import android.app.KeyguardManager
import androidx.sqlite.db.SupportSQLiteOpenHelper
import fieldvoice.core.security.DatabaseKeyProvider
import fieldvoice.core.security.FieldCipher
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.PlaintextFieldCipher
import fieldvoice.core.security.SecretStore
import fieldvoice.core.security.UploadRecipient
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

/**
 * SQLCipher key for the Room database (08 §10, 10 §4.1). The key is 32 random bytes wrapped by K_wrap;
 * it is handed to SQLCipher as a raw key (`x'<64 hex>'`), so there is no PBKDF2 on every open.
 */
class SqlCipherDatabaseKeyProvider(private val keys: KeyProvider) : DatabaseKeyProvider {
    override fun passphrase(): ByteArray = keys.dbPassphrase()

    /** For `Room.databaseBuilder(...).openHelperFactory(...)` (T2.3). Loads the native library. */
    fun supportFactory(): SupportSQLiteOpenHelper.Factory {
        loadNative()
        val key = passphrase()
        val literal = rawKeyLiteral(key)
        key.fill(0)
        return SupportOpenHelperFactory(literal)
    }

    companion object {
        @Volatile private var loaded = false

        fun loadNative() {
            if (loaded) return
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("sqlcipher")
                    loaded = true
                }
            }
        }

        /** SQLCipher's raw-key syntax: the key bytes are used as is (no key derivation). */
        fun rawKeyLiteral(key: ByteArray): ByteArray {
            require(key.size == 32) { "database key must be 32 bytes" }
            val hex = key.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return "x'$hex'".toByteArray(Charsets.US_ASCII)
        }
    }
}

/** What `CaptureSdk.configure` wires in (08 §10 `security-impl`). Keys live under `noBackupFilesDir`. */
class AndroidSecurity private constructor(
    val keys: KeyProvider,
    /** Refresh tokens and enrolment ids (T2.5), each wrapped by the same K_wrap. */
    val secrets: EncryptedSecretStore,
    /** New Session keys are sealed to K_read and the org's upload key when one is pinned (T5.7). */
    val hardened: Boolean,
    /**
     * The database's content columns (red team): in hardened mode sealed again to K_read, since the
     * SQLCipher key opens on a locked phone. Baseline: [PlaintextFieldCipher].
     */
    val fields: FieldCipher,
) {
    val fileCipher: FileCipher = StreamingFileCipher(keys)
    val database = SqlCipherDatabaseKeyProvider(keys)

    companion object {
        /**
         * Cheap: nothing touches the Keystore until the first file is opened. With [uploadKey] (the org key
         * pinned in [secrets]) and API 35+, hardened mode is on (10 §4.3); otherwise every key is baseline.
         */
        fun create(
            context: Context,
            user: String = KeystoreWrappingKey.DEFAULT_USER,
            uploadKey: ((SecretStore) -> UploadRecipient?)? = null,
        ): AndroidSecurity {
            val app = context.applicationContext
            val root = File(app.noBackupFilesDir, "fieldvoice-keys")
            val wrapping = KeystoreWrappingKey(app, user)
            val secrets = EncryptedSecretStore(File(root, "secrets"), wrapping)
            // Hardened mode needs API 35 (10 §4.3); below it nothing changes.
            val hardened = if (uploadKey != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                HardenedKeys(KeystoreReadKey(app, user)) { uploadKey(secrets) }
            } else {
                null
            }
            // The same switch as the Session keys: hardened once the org's upload key is pinned.
            val fields = if (hardened != null) {
                val keyguard = app.getSystemService(KeyguardManager::class.java)
                SealedFieldCipher(hardened.read, enabled = { hardened.upload() != null }, deviceLocked = { keyguard?.isDeviceLocked ?: true })
            } else {
                PlaintextFieldCipher
            }
            return AndroidSecurity(TinkKeyProvider(root, wrapping, user, hardened = hardened), secrets, hardened != null, fields)
        }
    }
}
