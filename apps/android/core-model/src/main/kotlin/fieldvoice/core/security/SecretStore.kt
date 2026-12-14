package fieldvoice.core.security

import java.io.IOException

/**
 * Secrets hook (08 §10): small named values kept encrypted at rest, such as the two refresh tokens
 * (12 R5, T2.5). `security-impl` wraps each value with the Keystore wrapping key (10 §4.1 `auth.enc`).
 *
 * Calls are blocking and cheap enough for a background thread. [get] returns null when the name was
 * never stored or was removed, and throws [IOException] when a value exists but can't be decrypted
 * (wrapping key gone, file swapped or damaged): callers treat that as "signed out".
 */
interface SecretStore {
    @Throws(IOException::class)
    fun get(name: String): String?

    /** Stores [value] durably (atomic replace) before returning. */
    @Throws(IOException::class)
    fun put(name: String, value: String)

    /** No-op when [name] is absent. */
    fun remove(name: String)

    companion object {
        private val NAME = Regex("[a-z0-9][a-z0-9._-]{0,63}")

        /** Names are file-name safe: lower case, digits, `.`, `_`, `-`; at most 64 characters. */
        fun checkName(name: String): String = name.also { require(NAME.matches(it)) { "bad secret name: $it" } }
    }
}

/**
 * The install's device key (10 §6.1 `K_dev`): EC P-256, non-exportable, StrongBox when the phone has it.
 * Its public key is sent at enrolment (`public_key_spki`). M5 signs DPoP proofs (RFC 9449, ES256) with
 * the same key, so tokens get bound to it without re-enrolling (plan 13 §6 risk "DPoP is unverified").
 */
interface DeviceKey {
    /** True once the key exists. Before sign-in the phone makes it with [create] (T5.3). */
    fun exists(): Boolean = true

    /**
     * Makes the key with [challenge] (the server's, `GET /devices/attestation-challenge`) in its attestation
     * certificate, so the server can tell the chain was made for this enrolment. No-op if the key exists.
     */
    fun create(challenge: ByteArray) {}

    /** DER SubjectPublicKeyInfo. Makes the key, unattested, if [create] wasn't called first. */
    fun publicKeySpki(): ByteArray

    /** DER certificates, leaf first, from Keystore attestation; empty when the platform gives none. */
    fun attestationChain(): List<ByteArray>

    /** ECDSA P-256 / SHA-256 signature over [data] in JOSE form (r ‖ s, 64 bytes), as DPoP's ES256 needs. */
    fun signEs256(data: ByteArray): ByteArray
}
