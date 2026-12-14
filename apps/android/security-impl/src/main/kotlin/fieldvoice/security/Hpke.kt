package fieldvoice.security

import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HpkePublicKey
import com.google.crypto.tink.util.Bytes
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 9180 HPKE, base mode, one suite: DHKEM(P-256, HKDF-SHA256), HKDF-SHA256, AES-256-GCM (T5.7, 10 §4.3).
 * A message is `enc ‖ ciphertext` (65 + n + 16 bytes), one AEAD message per context, no AAD.
 *
 * [seal] is Tink's `HybridEncrypt`. [open] is written out here because its one private-key step, the ECDH,
 * has to run inside the Android Keystore (`K_read` never leaves it), and Tink's HPKE decrypt only takes key
 * bytes. The rest of the receiver is plain HKDF and AES-GCM over public or derived values. The JVM tests
 * check both directions against Tink.
 */
object Hpke {
    const val ENC_SIZE = 65
    private const val N_SECRET = 32
    private const val N_K = 32
    private const val N_N = 12
    private const val TAG_BITS = 128
    private val VERSION = "HPKE-v1".toByteArray()
    private val KEM_SUITE = "KEM".toByteArray() + i2osp(0x0010, 2)
    private val SUITE = "HPKE".toByteArray() + i2osp(0x0010, 2) + i2osp(0x0001, 2) + i2osp(0x0002, 2)

    val PARAMS: HpkeParameters by lazy {
        HpkeParameters.builder()
            .setKemId(HpkeParameters.KemId.DHKEM_P256_HKDF_SHA256)
            .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
            .setAeadId(HpkeParameters.AeadId.AES_256_GCM)
            .setVariant(HpkeParameters.Variant.NO_PREFIX)
            .build()
    }

    /** Seals [plaintext] to [recipient] (an uncompressed P-256 point) with [info]. Needs no private key. */
    fun seal(recipient: ByteArray, plaintext: ByteArray, info: ByteArray): ByteArray {
        Tink.init()
        val pub = HpkePublicKey.create(PARAMS, Bytes.copyFrom(checkPoint(recipient)), null)
        val handle = KeysetHandle.newBuilder().addEntry(KeysetHandle.importKey(pub).withRandomId().makePrimary()).build()
        return handle.getPrimitive(RegistryConfiguration.get(), HybridEncrypt::class.java).encrypt(plaintext, info)
    }

    /**
     * Opens [message] sealed to [recipient] with [info]. [dh] is the recipient's ECDH with the sender's
     * ephemeral point (uncompressed), returning the shared x-coordinate: in the app, `K_read` in the Keystore.
     * Throws [GeneralSecurityException] if the message doesn't authenticate.
     */
    fun open(recipient: ByteArray, message: ByteArray, info: ByteArray, dh: (ByteArray) -> ByteArray): ByteArray {
        checkPoint(recipient)
        if (message.size < ENC_SIZE + TAG_BITS / 8) throw GeneralSecurityException("HPKE message too short")
        val enc = message.copyOfRange(0, ENC_SIZE)
        checkPoint(enc)
        // Decap (RFC 9180 §4.1)
        val z = dh(enc)
        if (z.size != 32) throw GeneralSecurityException("ECDH output must be 32 bytes")
        val eaePrk = labeledExtract(KEM_SUITE, ByteArray(0), "eae_prk", z)
        val shared = labeledExpand(KEM_SUITE, eaePrk, "shared_secret", enc + recipient, N_SECRET)
        // KeySchedule, mode_base (§5.1)
        val pskIdHash = labeledExtract(SUITE, ByteArray(0), "psk_id_hash", ByteArray(0))
        val infoHash = labeledExtract(SUITE, ByteArray(0), "info_hash", info)
        val context = byteArrayOf(0) + pskIdHash + infoHash
        val secret = labeledExtract(SUITE, shared, "secret", ByteArray(0))
        val key = labeledExpand(SUITE, secret, "key", context, N_K)
        val nonce = labeledExpand(SUITE, secret, "base_nonce", context, N_N) // seq 0: the base nonce itself
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        return c.doFinal(message, ENC_SIZE, message.size - ENC_SIZE)
    }

    /** The uncompressed point of [key]. */
    fun point(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    /** [point] as a JCA public key (for ECDH). */
    fun publicKey(point: ByteArray): ECPublicKey {
        checkPoint(point)
        val x = BigInteger(1, point.copyOfRange(1, 33))
        val y = BigInteger(1, point.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), P256)) as ECPublicKey
    }

    private val P256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    private fun checkPoint(p: ByteArray): ByteArray {
        if (p.size != ENC_SIZE || p[0] != 4.toByte()) throw GeneralSecurityException("not an uncompressed P-256 point")
        return p
    }

    private fun fixed(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size == 33 && b[0] == 0.toByte() -> b.copyOfRange(1, 33)
            b.size < 32 -> ByteArray(32 - b.size) + b
            else -> throw IllegalArgumentException("coordinate too large")
        }
    }

    private fun labeledExtract(suite: ByteArray, salt: ByteArray, label: String, ikm: ByteArray): ByteArray =
        extract(salt, VERSION + suite + label.toByteArray() + ikm)

    private fun labeledExpand(suite: ByteArray, prk: ByteArray, label: String, info: ByteArray, len: Int): ByteArray =
        expand(prk, i2osp(len, 2) + VERSION + suite + label.toByteArray() + info, len)

    /** HKDF-Extract; an empty salt is HashLen zeros (RFC 5869 §2.2), which HMAC treats the same. */
    private fun extract(salt: ByteArray, ikm: ByteArray): ByteArray = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)

    private fun expand(prk: ByteArray, info: ByteArray, len: Int): ByteArray {
        require(len <= 32) // one block is all this suite needs
        return hmac(prk, info + byteArrayOf(1)).copyOf(len)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun i2osp(v: Int, n: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array().copyOfRange(4 - n, 4)
}
