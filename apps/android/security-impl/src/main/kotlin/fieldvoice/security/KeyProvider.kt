package fieldvoice.security

import com.google.crypto.tink.Aead
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.UploadRecipient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64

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
 * Hardened mode (10 §4.3, T5.7, API 35+ with an org upload key pinned): a new **Session** data key is
 * not wrapped by K_wrap but sealed with HPKE twice, to `K_read` (opens only while the device is unlocked)
 * and to the org's upload key (the manifest's `enc` block):
 *
 * ```
 * K_read.pub ─┐
 *             ├─ HPKE ─► data key per Session     keysets/<user>.dek/<scope>.hpke
 * upload pub ─┘
 * ```
 *
 * Shift logs stay baseline: the shift log is written all shift long, after any process restart.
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

    /** A hardened Session's key as wrapped for the org's upload key (the manifest `enc`); null if baseline. */
    fun uploadWrap(scope: KeyScope): SessionManifest.Enc? = null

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
    /** Null below API 35: every key is baseline. */
    private val hardened: HardenedKeys? = null,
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
        val sealed = hpkeFile(scope)
        // A hardened key is opened with K_read for each read and not cached, so it isn't left in memory
        // after the phone locks. Keys made in this process stay cached: capture keeps writing with them.
        if (!f.exists() && sealed.exists()) return primitive(openSealed(scope, sealed))
        val upload = hardened?.upload?.takeIf { scope.isSession }?.invoke()
        val handle = if (f.exists()) {
            unwrap("data key $scope") { TinkProtoKeysetFormat.parseEncryptedKeyset(f.readBytes(), installAead(), aad, RegistryConfiguration.get()) }
        } else if (create && upload != null) {
            KeysetHandle.generateNew(STREAMING_PARAMS, RegistryConfiguration.get()).also { writeSealed(scope, sealed, it, upload) }
        } else if (create) {
            KeysetHandle.generateNew(STREAMING_PARAMS, RegistryConfiguration.get()).also {
                writeAtomically(f, TinkProtoKeysetFormat.serializeEncryptedKeyset(it, installAead(), aad, RegistryConfiguration.get()))
            }
        } else {
            return null
        }
        return primitive(handle).also { cache[scope] = it }
    }

    @Synchronized
    override fun deleteKey(scope: KeyScope) {
        cache.remove(scope)
        for (f in listOf(dekFile(scope), hpkeFile(scope))) {
            if (f.exists() && !f.delete()) throw IOException("could not delete data key $scope")
        }
    }

    @Synchronized
    override fun uploadWrap(scope: KeyScope): SessionManifest.Enc? {
        val f = hpkeFile(scope)
        if (!f.exists()) return null
        val s = SealedKey.read(f)
        return SessionManifest.Enc.of(kid = s.uploadKid, wrappedDek = B64U.encodeToString(s.forUpload))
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
        hardened?.read?.delete()
    }

    private fun dekFile(scope: KeyScope) = File(dekDir, "$scope.pb")

    private fun hpkeFile(scope: KeyScope) = File(dekDir, "$scope.hpke")

    private fun primitive(h: KeysetHandle): StreamingAead = h.getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)

    /** Seals [handle] to K_read and to [upload], durably, before any file is written under it. */
    private fun writeSealed(scope: KeyScope, f: File, handle: KeysetHandle, upload: UploadRecipient) {
        val read = checkNotNull(hardened).read
        val plain = TinkProtoKeysetFormat.serializeKeyset(handle, InsecureSecretKeyAccess.get())
        try {
            val info = info(scope)
            writeAtomically(f, SealedKey(Hpke.seal(read.publicKey(), plain, info), upload.kid, Hpke.seal(upload.publicKey, plain, info)).encode())
        } finally {
            plain.fill(0)
        }
    }

    /** Opens a hardened key with K_read: [KeyLockedException] while the device is locked. */
    private fun openSealed(scope: KeyScope, f: File): KeysetHandle {
        val read = hardened?.read ?: throw KeyUnavailableException("$scope is sealed to K_read but hardened mode is off")
        val s = SealedKey.read(f)
        val plain = unwrap("data key $scope") { Hpke.open(read.publicKey(), s.forRead, info(scope), read::agree) }
        try {
            return unwrap("data key $scope") { TinkProtoKeysetFormat.parseKeyset(plain, InsecureSecretKeyAccess.get()) }
        } finally {
            plain.fill(0)
        }
    }

    /** Binds a sealed key to its Session (SessionManifest.Enc.info): the same for both recipients. */
    private fun info(scope: KeyScope) = "fv1|dek|$scope".toByteArray(Charsets.UTF_8)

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

    /**
     * `<scope>.hpke`: `"FVH1" ‖ u16 n ‖ HPKE to K_read ‖ u8 n ‖ upload kid ‖ u16 n ‖ HPKE to the upload key`.
     * Only the HPKE messages are secret-bearing; a swapped file fails to open (the info names the scope).
     */
    private class SealedKey(val forRead: ByteArray, val uploadKid: String, val forUpload: ByteArray) {
        fun encode(): ByteArray {
            val kid = uploadKid.toByteArray(Charsets.US_ASCII)
            require(kid.size in 1..255 && forRead.size <= 0xFFFF && forUpload.size <= 0xFFFF)
            return ByteBuffer.allocate(4 + 2 + forRead.size + 1 + kid.size + 2 + forUpload.size)
                .put(MAGIC).putShort(forRead.size.toShort()).put(forRead)
                .put(kid.size.toByte()).put(kid)
                .putShort(forUpload.size.toShort()).put(forUpload).array()
        }

        companion object {
            private val MAGIC = "FVH1".toByteArray()

            fun read(f: File): SealedKey = try {
                val b = ByteBuffer.wrap(f.readBytes())
                val m = ByteArray(4).also(b::get)
                if (!m.contentEquals(MAGIC)) throw KeyUnavailableException("${f.name}: not a sealed key")
                val read = ByteArray(b.short.toInt() and 0xFFFF).also(b::get)
                val kid = ByteArray(b.get().toInt() and 0xFF).also(b::get).toString(Charsets.US_ASCII)
                val up = ByteArray(b.short.toInt() and 0xFFFF).also(b::get)
                SealedKey(read, kid, up)
            } catch (e: BufferUnderflowException) {
                throw KeyUnavailableException("${f.name}: truncated", e)
            }
        }
    }

    companion object {
        private val B64U = Base64.getUrlEncoder().withoutPadding()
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
