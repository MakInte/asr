package fieldvoice.core.security

import java.io.IOException

/**
 * A data key exists but opens only while the device is unlocked (hardened mode, 10 §4.3, T5.7). The data
 * is intact: callers retry after an unlock and must never treat the file as missing or damaged.
 */
class KeyLockedException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * [runCatching] that lets [KeyLockedException] through: a hardened file that can't be read while the phone
 * is locked is intact, and must not be mistaken for a missing or corrupt one.
 */
inline fun <T> runCatchingUnlessLocked(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: KeyLockedException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

/** True if [t] or one of its causes is a [KeyLockedException]. */
fun isKeyLocked(t: Throwable): Boolean = generateSequence(t) { it.cause }.take(8).any { it is KeyLockedException }

/**
 * The org's upload key as this install pinned it at enrolment (T5.7, 12 R3): each hardened Session's
 * data key is also wrapped to it, so the server can read what the phone sends while the phone is locked.
 * [publicKey] is an uncompressed P-256 point (65 bytes); [kid] is the key's RFC 7638 JWK thumbprint.
 */
class UploadRecipient(val kid: String, publicKey: ByteArray) {
    val publicKey: ByteArray = publicKey.copyOf()

    init {
        require(this.publicKey.size == 65 && this.publicKey[0] == 4.toByte()) { "not an uncompressed P-256 point" }
    }
}
