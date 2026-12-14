package fieldvoice.security

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom

/**
 * Key storage hook (08 §10), Keystore-backed (10 §4.1):
 *
 * ```
 * K_wrap (Keystore AES-256-GCM, WrappingKey)
 *  ├─ wraps ─► Tink AEAD keyset "install"        keysets/<user>.pb
 *  │             └─ wraps ─► data key per scope   keysets/<user>.dek/<scope>.pb  (StreamingAead)
 *  └─ wraps ─► SQLCipher key (32 random bytes)    db.key.enc
 * ```
 *
 * Deleting a scope's data key makes that Session's (or shift log's) files unreadable for good.
 * Lives here, not in core-model, because its types are Tink's; other modules only see `FileCipher`
 * and `DatabaseKeyProvider`.
 */
interface KeyProvider {
    /**
     * The data key of [scope]. With [create], a missing key is generated and stored durably before it
     * is returned (so no file can be written under a key that isn't on disk). Null if absent and not
     * [create]. Throws [KeyUnavailableException] if a stored key can't be unwrapped.
     */
    fun streamingKey(scope: KeyScope, create: Boolean): StreamingAead?

    /** Crypto-shreds [scope]. No-op if it has no key. */
    fun deleteKey(scope: KeyScope)

    /** Raw 32-byte database key, created on first use. Returns a copy. */
    fun dbPassphrase(): ByteArray

    /** Deletes every key this provider stores, including the wrapping key (sign-out, remote wipe; 10 §4.5). */
    fun wipe()
}

/** A stored key exists but can't be used (wrapping key gone, file corrupt or swapped). */
class KeyUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * [KeyProvider] over files in [root] (the app passes `noBackupFilesDir`, never backed up, 10 §4.6) and
 * a [WrappingKey]. Every wrapped blob is bound to its role by AAD, so key files can't be swapped.
 * Thread-safe. On the JVM tests use an in-memory [WrappingKey].
 */
class TinkKeyProvider(
    private val root: File,
    private val wrapping: WrappingKey,
    user: String = KeystoreWrappingKey.DEFAULT_USER,
    private val random: SecureRandom = SecureRandom(),
) : KeyProvider {
    private val user = KeyScope.checkName(user)
    private val installFile = File(root, "keysets/${this.user}.pb")
    private val dekDir = File(root, "keysets/${this.user}.dek")
    private val dbKeyFile = File(root, "db.key.enc")

    private var install: Aead? = null
    private val cache = object : LinkedHashMap<KeyScope, StreamingAead>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<KeyScope, StreamingAead>?) = size > CACHE_SIZE
    }

    @Synchronized
    override fun streamingKey(scope: KeyScope, create: Boolean): StreamingAead? {
        cache[scope]?.let { return it }
        Tink.init()
        val f = dekFile(scope)
        val aad = "fv1|dek|${user}|$scope".toByteArray()
        val handle = if (f.exists()) {
            unwrap("data key $scope") { TinkProtoKeysetFormat.parseEncryptedKeyset(f.readBytes(), installAead(), aad, RegistryConfiguration.get()) }
        } else if (create) {
            KeysetHandle.generateNew(STREAMING_PARAMS, RegistryConfiguration.get()).also {
                writeAtomically(f, TinkProtoKeysetFormat.serializeEncryptedKeyset(it, installAead(), aad, RegistryConfiguration.get()))
            }
        } else {
            return null
        }
        return handle.getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java).also { cache[scope] = it }
    }

    @Synchronized
    override fun deleteKey(scope: KeyScope) {
        cache.remove(scope)
        val f = dekFile(scope)
        if (f.exists() && !f.delete()) throw IOException("could not delete data key $scope")
    }

    @Synchronized
    override fun dbPassphrase(): ByteArray {
        if (dbKeyFile.exists()) {
            val w = wrapping.aead(create = false) ?: throw KeyUnavailableException("wrapping key missing: database key unreadable")
            return unwrap("database key") { w.decrypt(dbKeyFile.readBytes(), AAD_DB) }
        }
        val key = ByteArray(32).also(random::nextBytes)
        writeAtomically(dbKeyFile, checkNotNull(wrapping.aead(create = true)).encrypt(key, AAD_DB))
        return key
    }

    @Synchronized
    override fun wipe() {
        cache.clear()
        install = null
        dekDir.deleteRecursively()
        installFile.delete()
        dbKeyFile.delete()
        wrapping.delete()
    }

    private fun dekFile(scope: KeyScope) = File(dekDir, "$scope.pb")

    /** The middle layer: a Tink AEAD keyset wrapped by K_wrap, unwrapped once per process. */
    private fun installAead(): Aead {
        install?.let { return it }
        val handle = if (installFile.exists()) {
            val w = wrapping.aead(create = false) ?: throw KeyUnavailableException("wrapping key missing: keyset unreadable")
            unwrap("install keyset") { TinkProtoKeysetFormat.parseEncryptedKeyset(installFile.readBytes(), w, AAD_INSTALL, RegistryConfiguration.get()) }
        } else {
            KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM, RegistryConfiguration.get()).also {
                val w = checkNotNull(wrapping.aead(create = true))
                writeAtomically(installFile, TinkProtoKeysetFormat.serializeEncryptedKeyset(it, w, AAD_INSTALL, RegistryConfiguration.get()))
            }
        }
        return handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java).also { install = it }
    }

    private inline fun <T> unwrap(what: String, block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw KeyUnavailableException("$what can't be unwrapped", e)
    }

    companion object {
        private const val CACHE_SIZE = 32
        private val AAD_INSTALL = "fv1|keyset|install".toByteArray()
        private val AAD_DB = "fv1|db".toByteArray()

        /** 10 §4.2 key type with 64 KiB segments (one record of [StreamingFileCipher] ≈ one segment). */
        val STREAMING_PARAMS: AesGcmHkdfStreamingParameters by lazy {
            AesGcmHkdfStreamingParameters.builder()
                .setKeySizeBytes(32)
                .setDerivedAesGcmKeySizeBytes(32)
                .setHkdfHashType(AesGcmHkdfStreamingParameters.HashType.SHA256)
                .setCiphertextSegmentSizeBytes(64 * 1024)
                .build()
        }
    }
}

internal object Tink {
    private val registered by lazy {
        AeadConfig.register()
        StreamingAeadConfig.register()
        HybridConfig.register()
    }

    fun init() = registered
}

/** Writes `<f>.tmp`, fsyncs, renames over [f]. A crash leaves the old file or the new one, never half. */
internal fun writeAtomically(f: File, bytes: ByteArray) {
    f.parentFile?.mkdirs()
    val tmp = File(f.parentFile, f.name + ".tmp")
    FileOutputStream(tmp).use { out ->
        out.write(bytes)
        out.fd.sync()
    }
    if (!tmp.renameTo(f)) {
        tmp.delete()
        throw IOException("could not rename ${tmp.name}")
    }
}
