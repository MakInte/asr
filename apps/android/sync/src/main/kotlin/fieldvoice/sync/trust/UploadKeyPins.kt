package fieldvoice.sync.trust

import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.security.SecretStore
import fieldvoice.core.security.UploadRecipient
import fieldvoice.sync.api.UploadKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The org's upload key this install seals hardened Sessions to (T5.7, 10 §4.3, 12 R3). Taken at enrolment
 * and every check-in, but only if the org's receipt key this install pinned signed it, directly or through
 * an endorsed rotation ([ReceiptKeyPins.resolve]). So a newer upload key is a signed update, and a key the
 * org never signed (a proxy, a compromised CDN) is never used.
 */
class UploadKeyPins(private val store: SecretStore, private val receipts: ReceiptKeyPins) {
    private val json = Json { ignoreUnknownKeys = true }

    /** The pinned key; null before the org has one (hardened mode stays off) or if the store is unreadable. */
    fun current(): UploadRecipient? = runCatching {
        store.get(KEY)?.let { json.decodeFromString(Pinned.serializer(), it) }?.let { UploadRecipient(it.kid, point(it.jwk)) }
    }.getOrNull()

    /** Verifies [key] through the pinned receipt keys and pins it. Returns why not if it doesn't verify. */
    @Synchronized
    fun pin(key: UploadKey): String? {
        try {
            if (key.alg != SessionManifest.Enc.ALG) return "unknown alg ${key.alg}"
            if (key.jwk.kty != "EC" || key.jwk.crv != "P-256") return "not a P-256 key"
            if (key.jwk.thumbprint() != key.kid) return "kid is not the key's thumbprint"
            point(key.jwk)
            val signerKid = Jose.header(key.jws)["kid"]?.jsonPrimitive?.contentOrNull ?: return "no kid"
            val signer = receipts.resolve(signerKid, key.endorsements)
            val body = json.decodeFromString(Statement.serializer(), Jose.verify(key.jws, signer.jwk, DeviceUploadTrust.UPLOAD_KEY_TYP).decodeToString())
            if (body.kid != key.kid || body.jwk != key.jwk || body.alg != key.alg) return "the signed statement names another key"
        } catch (e: JoseException) {
            return "signature: ${e.message}"
        } catch (e: IllegalArgumentException) { // SerializationException included
            return "statement: ${e.message}"
        }
        store.put(KEY, json.encodeToString(Pinned.serializer(), Pinned(key.kid, key.jwk)))
        return null
    }

    fun clear() = store.remove(KEY)

    @Serializable private data class Pinned(val kid: String, val jwk: EcJwk)

    @Serializable private data class Statement(val kid: String, val jwk: EcJwk, val alg: String)

    private fun point(jwk: EcJwk): ByteArray {
        val x = Jose.unb64(jwk.x)
        val y = Jose.unb64(jwk.y)
        require(x.size == 32 && y.size == 32) { "P-256 coordinates are 32 bytes" }
        Jose.publicKey(jwk) // rejects a point that isn't on the curve
        return byteArrayOf(4) + x + y
    }

    companion object {
        private const val KEY = "upload.key"
    }
}
