package fieldvoice.security

import android.content.Context
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import fieldvoice.core.security.DeviceKey
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * `K_dev` (10 §6.1, 11 §3.4) in the Android Keystore: EC P-256, SIGN only, non-exportable, StrongBox when
 * available. [create] makes it with a key-attestation chain whose challenge is the server's (T5.3), before
 * sign-in, because the key signs the token request's DPoP proof. No user-auth binding: uploads run with the
 * screen locked. One key per install; [delete] on sign-out with purge or remote wipe.
 */
class KeystoreDeviceKey(
    context: Context,
    private val alias: String = ALIAS,
) : DeviceKey {
    private val strongBox = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    override fun exists(): Boolean = synchronized(this) { keyStore().containsAlias(alias) }

    override fun create(challenge: ByteArray) = synchronized(this) { ensure(challenge) }

    override fun publicKeySpki(): ByteArray = synchronized(this) {
        ensure()
        keyStore().getCertificate(alias).publicKey.encoded
    }

    override fun attestationChain(): List<ByteArray> = synchronized(this) {
        ensure()
        keyStore().getCertificateChain(alias)?.takeIf { it.size > 1 }?.map { it.encoded }.orEmpty()
    }

    override fun signEs256(data: ByteArray): ByteArray {
        val key = synchronized(this) { ensure(); keyStore().getKey(alias, null) as PrivateKey }
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(data)
            sign()
        }
        return Es256.derToJose(der)
    }

    @Synchronized
    fun delete() {
        keyStore().deleteEntry(alias)
    }

    private fun keyStore() = KeyStore.getInstance(KeystoreWrappingKey.PROVIDER).apply { load(null) }

    /** Makes the key if it doesn't exist; attested only when there is a [challenge]. */
    private fun ensure(challenge: ByteArray? = null) {
        if (keyStore().containsAlias(alias)) return
        fun spec(sb: Boolean, attest: Boolean) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setIsStrongBoxBacked(sb)
            .apply { if (attest) setAttestationChallenge(challenge) }
            .build()
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KeystoreWrappingKey.PROVIDER)
        // StrongBox first, then TEE; attestation can fail on some builds (ProviderException). The key is then
        // made without it, and the server refuses the enrolment unless an admin overrides it (T5.3).
        val attest = listOfNotNull(true.takeIf { challenge != null }, false)
        val attempts = listOfNotNull(true.takeIf { strongBox }, false).flatMap { sb -> attest.map { sb to it } }
        var last: Exception? = null
        for ((sb, attest) in attempts) {
            try {
                gen.initialize(spec(sb, attest))
                gen.generateKeyPair()
                return
            } catch (e: StrongBoxUnavailableException) {
                last = e
            } catch (e: ProviderException) {
                last = e
            }
        }
        throw IllegalStateException("device key generation failed", last)
    }

    companion object {
        const val ALIAS = "fieldvoice.kdev"
    }
}

/** ES256 signature encodings (RFC 7518 §3.4): JOSE wants fixed-size r ‖ s, Java gives ASN.1 DER. */
object Es256 {
    fun derToJose(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte()) { "not a DER ECDSA signature" }
        var i = 2
        if (der[1].toInt() and 0x80 != 0) i += der[1].toInt() and 0x7f
        fun int(): ByteArray {
            require(der[i] == 0x02.toByte()) { "not a DER INTEGER" }
            val len = der[i + 1].toInt() and 0xff
            val v = der.copyOfRange(i + 2, i + 2 + len)
            i += 2 + len
            val trimmed = v.dropWhile { it == 0.toByte() }.toByteArray()
            require(trimmed.size <= 32) { "integer longer than 32 bytes" }
            return ByteArray(32 - trimmed.size) + trimmed
        }
        return int() + int()
    }
}
