package fieldvoice.security

import fieldvoice.core.security.FieldCipher
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.SealedFieldException
import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardened-mode column encryption (red team, 10 §4.3) over `K_read`, built like the hardened audio:
 *
 * ```
 * K_read.pub ─ HPKE ─► field key (AES-256, one per process)   in every value, sealed
 *                        └─ AES-GCM ─► column value              in every value
 * ```
 *
 * A value is `"FVF1" ‖ u16 n ‖ field key sealed to K_read (n bytes) ‖ 12-byte nonce ‖ ciphertext ‖ tag`;
 * the GCM AAD is that header followed by the caller's AAD (row and column), so a value can't move to
 * another row and its sealed key can't be swapped.
 *
 * Sealing needs only K_read's public half, so a locked phone keeps storing what it captures and fetches.
 * The field key this process made stays in memory (as the Session keys it makes do, [TinkKeyProvider]):
 * what this process wrote it can read back while locked. Anything older needs K_read's private half,
 * which opens only while the device is unlocked. A key opened that way is kept only until the device
 * locks again ([deviceLocked]), so after a lock, older values need another unlock.
 *
 * [enabled] is hardened mode itself (an org upload key pinned): off, nothing new is sealed, but values
 * already sealed still open. Once on it stays on for the process.
 */
class SealedFieldCipher(
    private val read: ReadKey,
    private val enabled: () -> Boolean,
    /** `KeyguardManager.isDeviceLocked`: true drops the keys opened with K_read. */
    private val deviceLocked: () -> Boolean,
    private val random: SecureRandom = SecureRandom(),
) : FieldCipher {
    private class FieldKey(val key: ByteArray, val sealed: ByteArray)

    private var writeKey: FieldKey? = null
    private val opened = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
            (size > OPENED_MAX).also { if (it) eldest.value.fill(0) }
    }

    /** Latched: once hardened mode is seen on, a momentarily unreadable pin doesn't turn it off. */
    @Volatile private var on = false

    override fun sealing(): Boolean = on || enabled().also { if (it) on = true }

    @Synchronized
    override fun seal(plain: ByteArray, aad: ByteArray): ByteArray {
        val k = writeKey ?: newKey().also { writeKey = it }
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = header(k.sealed)
        val c = gcm(Cipher.ENCRYPT_MODE, k.key, nonce)
        c.updateAAD(header)
        c.updateAAD(aad)
        val ct = c.doFinal(plain)
        return ByteBuffer.allocate(header.size + NONCE_BYTES + ct.size).put(header).put(nonce).put(ct).array()
    }

    @Synchronized
    override fun open(sealed: ByteArray, aad: ByteArray): ByteArray {
        val v = parse(sealed)
        val key = keyFor(v.sealedKey)
        return try {
            val c = gcm(Cipher.DECRYPT_MODE, key, v.nonce)
            c.updateAAD(v.header)
            c.updateAAD(aad)
            c.doFinal(sealed, v.bodyOffset, sealed.size - v.bodyOffset)
        } catch (e: GeneralSecurityException) {
            throw SealedFieldException("sealed value doesn't authenticate", e)
        }
    }

    /** Forgets the keys opened with K_read (not the one this process seals with). */
    @Synchronized
    fun forgetOpened() {
        opened.values.forEach { it.fill(0) }
        opened.clear()
    }

    private fun keyFor(sealedKey: ByteArray): ByteArray {
        writeKey?.let { if (it.sealed.contentEquals(sealedKey)) return it.key }
        if (deviceLocked()) forgetOpened()
        val id = B64.encodeToString(sealedKey)
        opened[id]?.let { return it }
        val key = try {
            Hpke.open(read.publicKey(), sealedKey, INFO, read::agree)
        } catch (e: KeyLockedException) {
            throw e
        } catch (e: GeneralSecurityException) {
            throw SealedFieldException("field key doesn't open with K_read", e)
        } catch (e: IOException) {
            throw SealedFieldException("K_read unavailable", e)
        }
        if (key.size != KEY_BYTES) throw SealedFieldException("field key has the wrong size")
        opened[id] = key
        return key
    }

    private fun newKey(): FieldKey {
        val key = ByteArray(KEY_BYTES).also(random::nextBytes)
        return FieldKey(key, Hpke.seal(read.publicKey(), key, INFO))
    }

    private class Parsed(val header: ByteArray, val sealedKey: ByteArray, val nonce: ByteArray, val bodyOffset: Int)

    private fun parse(b: ByteArray): Parsed = try {
        val buf = ByteBuffer.wrap(b)
        val m = ByteArray(MAGIC.size).also(buf::get)
        if (!m.contentEquals(MAGIC)) throw SealedFieldException("not a sealed value")
        val n = buf.short.toInt() and 0xFFFF
        val sealedKey = ByteArray(n).also(buf::get)
        val nonce = ByteArray(NONCE_BYTES).also(buf::get)
        if (buf.remaining() < TAG_BYTES) throw SealedFieldException("sealed value truncated")
        Parsed(b.copyOfRange(0, MAGIC.size + 2 + n), sealedKey, nonce, buf.position())
    } catch (e: BufferUnderflowException) {
        throw SealedFieldException("sealed value truncated", e)
    }

    private fun header(sealedKey: ByteArray): ByteArray =
        ByteBuffer.allocate(MAGIC.size + 2 + sealedKey.size).put(MAGIC).putShort(sealedKey.size.toShort()).put(sealedKey).array()

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce)) }

    companion object {
        private val MAGIC = "FVF1".toByteArray(Charsets.US_ASCII)
        private val INFO = "fv1|field-key".toByteArray(Charsets.UTF_8)
        private val B64 = Base64.getEncoder()
        private const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12
        private const val TAG_BYTES = 16
        private const val OPENED_MAX = 64
    }
}
