package fieldvoice.sync.auth

import fieldvoice.core.security.DeviceKey
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

/**
 * DPoP proofs (RFC 9449 §4) signed with the device key `K_dev` (10 §6.1), so Keycloak binds both slots'
 * tokens to this install (`cnf.jkt`, 12 open question 1). Checked against Keycloak 26.8.2 by
 * `deploy/dpop-spike.py`: a public client's refresh token then works only with a proof from the same key,
 * and the binding survives rotation.
 *
 * [onSigned] gets each signature's duration in nanoseconds (10 §13 wants TEE vs StrongBox numbers).
 */
class DpopSigner(
    private val key: DeviceKey,
    private val clock: () -> Long = System::currentTimeMillis,
    private val jti: () -> String = { UUID.randomUUID().toString() },
    private val onSigned: (Long) -> Unit = {},
) {
    /** The public key as a JWK (RFC 7517), P-256. */
    val jwk: JsonObject by lazy {
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(key.publicKeySpki())) as ECPublicKey
        buildJsonObject {
            put("kty", "EC")
            put("crv", "P-256")
            put("x", b64(unsigned32(pub.w.affineX.toByteArray())))
            put("y", b64(unsigned32(pub.w.affineY.toByteArray())))
        }
    }

    /** RFC 7638 thumbprint of [jwk]: what Keycloak puts in `cnf.jkt` and the server compares with enrolment. */
    val thumbprint: String by lazy {
        val j = jwk
        // Required members only, in lexicographic order, no whitespace.
        val canonical = """{"crv":${j["crv"]},"kty":${j["kty"]},"x":${j["x"]},"y":${j["y"]}}"""
        b64(sha256(canonical.encodeToByteArray()))
    }

    /**
     * A proof for one request. `htu` is [url] without query and fragment (§4.2). [nonce] is the server's
     * last `DPoP-Nonce`, if it sent one; [accessToken] adds `ath` for resource requests (T5.2).
     */
    fun proof(method: String, url: HttpUrl, nonce: String? = null, accessToken: String? = null): String {
        val header = buildJsonObject {
            put("typ", "dpop+jwt")
            put("alg", "ES256")
            put("jwk", jwk)
        }
        val claims = buildJsonObject {
            put("jti", jti())
            put("htm", method.uppercase())
            put("htu", htu(url))
            put("iat", clock() / 1000)
            nonce?.let { put("nonce", it) }
            accessToken?.let { put("ath", b64(sha256(it.encodeToByteArray()))) }
        }
        val input = b64(header.toString().encodeToByteArray()) + "." + b64(claims.toString().encodeToByteArray())
        val start = System.nanoTime()
        val signature = key.signEs256(input.encodeToByteArray())
        onSigned(System.nanoTime() - start)
        check(signature.size == 64) { "ES256 signature must be r ‖ s, 64 bytes" }
        return input + "." + b64(signature)
    }

    companion object {
        fun htu(url: HttpUrl): String = url.newBuilder().query(null).fragment(null).build().toString()

        private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        /** BigInteger bytes (signed, minimal) → exactly 32 bytes, big-endian. */
        private fun unsigned32(bytes: ByteArray): ByteArray {
            val trimmed = bytes.dropWhile { it == 0.toByte() }.toByteArray()
            require(trimmed.size <= 32) { "coordinate longer than 32 bytes" }
            return ByteArray(32 - trimmed.size) + trimmed
        }
    }
}
