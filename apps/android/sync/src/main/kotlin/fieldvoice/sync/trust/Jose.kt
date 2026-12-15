package fieldvoice.sync.trust

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64

/** A P-256 public key as a JWK (RFC 7517); `kid`s are its RFC 7638 thumbprint. */
@Serializable
data class EcJwk(val kty: String = "EC", val crv: String = "P-256", val x: String, val y: String) {
    /** RFC 7638: the required members in lexicographic order, no whitespace. */
    fun thumbprint(): String =
        Jose.b64(MessageDigest.getInstance("SHA-256").digest("""{"crv":"$crv","kty":"$kty","x":"$x","y":"$y"}""".encodeToByteArray()))
}

class JoseException(message: String) : Exception(message)

/** The ES256 compact JWS this app needs (T5.4): sign with a [sign] function, verify with a JWK. */
object Jose {
    private val enc: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val dec: Base64.Decoder = Base64.getUrlDecoder()
    private val P256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun b64(bytes: ByteArray): String = enc.encodeToString(bytes)

    fun unb64(s: String): ByteArray {
        if (s.any { it == '=' || it == '+' || it == '/' }) throw JoseException("not base64url without padding")
        return try { dec.decode(s) } catch (e: IllegalArgumentException) { throw JoseException("not base64url") }
    }

    /** A compact JWS; detached (RFC 7515 Appendix F) leaves the payload segment empty. [sign] returns r ‖ s. */
    fun sign(header: JsonObject, payload: ByteArray, detached: Boolean, sign: (ByteArray) -> ByteArray): String {
        val h = b64(header.toString().encodeToByteArray())
        val p = b64(payload)
        val sig = sign("$h.$p".encodeToByteArray())
        if (sig.size != 64) throw JoseException("ES256 signatures are r ‖ s, 64 bytes")
        return if (detached) "$h..${b64(sig)}" else "$h.$p.${b64(sig)}"
    }

    /** The protected header of a compact JWS, unverified: only to pick the key. */
    fun header(compact: String): JsonObject {
        val parts = compact.split('.')
        if (parts.size != 3) throw JoseException("not a compact JWS")
        return try {
            Json.parseToJsonElement(unb64(parts[0]).decodeToString()).jsonObject
        } catch (e: IllegalArgumentException) {
            throw JoseException("header is not a JSON object")
        }
    }

    /** The payload of [compact] if [key] signed it with ES256 and its `typ` is [typ]; throws otherwise. */
    fun verify(compact: String, key: EcJwk, typ: String): ByteArray {
        val parts = compact.split('.')
        if (parts.size != 3 || parts[1].isEmpty()) throw JoseException("not a compact JWS with a payload")
        val header = header(compact)
        if (header["alg"]?.jsonPrimitive?.contentOrNull != "ES256") throw JoseException("alg must be ES256")
        if (header["typ"]?.jsonPrimitive?.contentOrNull != typ) throw JoseException("typ must be $typ")
        if ("crit" in header || "b64" in header) throw JoseException("crit and b64 are not supported")
        val sig = unb64(parts[2])
        if (sig.size != 64) throw JoseException("ES256 signatures are 64 bytes")
        val ok = Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey(key))
            update("${parts[0]}.${parts[1]}".encodeToByteArray())
            verify(der(sig))
        }
        if (!ok) throw JoseException("signature does not verify")
        return unb64(parts[1])
    }

    fun publicKey(jwk: EcJwk): ECPublicKey {
        if (jwk.kty != "EC" || jwk.crv != "P-256") throw JoseException("not a P-256 JWK")
        val point = ECPoint(BigInteger(1, unb64(jwk.x)), BigInteger(1, unb64(jwk.y)))
        return try {
            KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, P256)) as ECPublicKey
        } catch (e: java.security.GeneralSecurityException) {
            throw JoseException("not a point on P-256")
        }
    }

    /** JOSE r ‖ s → the DER SEQUENCE { INTEGER r, INTEGER s } that `SHA256withECDSA` reads on every platform. */
    private fun der(sig: ByteArray): ByteArray {
        fun integer(b: ByteArray): ByteArray {
            val v = BigInteger(1, b).toByteArray() // minimal, with a 0x00 when the high bit is set
            return byteArrayOf(0x02, v.size.toByte()) + v
        }
        val body = integer(sig.copyOfRange(0, 32)) + integer(sig.copyOfRange(32, 64))
        return ByteArrayOutputStream().apply { write(0x30); write(body.size); write(body) }.toByteArray()
    }
}
