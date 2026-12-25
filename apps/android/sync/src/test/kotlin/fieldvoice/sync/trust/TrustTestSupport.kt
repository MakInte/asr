package fieldvoice.sync.trust

import fieldvoice.core.model.Jcs
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.security.MemorySecretStore
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.sync.api.ReceiptKey
import fieldvoice.sync.api.UploadKey
import fieldvoice.sync.api.SignedReceipt
import fieldvoice.sync.auth.SoftDeviceKey
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

fun es256(pair: KeyPair, data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSAinP1363Format").run {
    initSign(pair.private)
    update(data)
    sign()
}

fun jwkOf(pub: PublicKey): EcJwk {
    val w = (pub as ECPublicKey).w
    fun c(v: java.math.BigInteger) = Jose.b64(v.toByteArray().dropWhile { it == 0.toByte() }.toByteArray().let { ByteArray(32 - it.size) + it })
    return EcJwk(x = c(w.affineX), y = c(w.affineY))
}

/** An org receipt key as the API holds it (services/api `signing.py`): signs receipts, endorses its successor. */
class OrgKeyFixture {
    val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val jwk = jwkOf(pair.public)
    val kid = jwk.thumbprint()
    val receiptKey = ReceiptKey(kid, jwk)

    fun signReceipt(fields: SignedReceipt): String =
        Jose.sign(header(DeviceUploadTrust.RECEIPT_TYP), Jcs.canonicalize(FieldVoiceJson.encodeToJsonElement(SignedReceipt.serializer(), fields)), false) { es256(pair, it) }

    fun signReceipt(payload: JsonElement): String =
        Jose.sign(header(DeviceUploadTrust.RECEIPT_TYP), Jcs.canonicalize(payload), false) { es256(pair, it) }

    /** The API's effective config (`config.get_config`): the payload signed as `fv-config-effective+jws`. */
    fun signConfig(payload: JsonElement): String =
        Jose.sign(header(DeviceUploadTrust.CONFIG_TYP), Jcs.canonicalize(payload), false) { es256(pair, it) }

    /** This key's endorsement of [next] (a rotation to [version]). */
    fun endorse(next: OrgKeyFixture, version: Int): String {
        val body = buildJsonObject {
            put("org_id", "org-test")
            put("version", version)
            put("kid", next.kid)
            put("jwk", FieldVoiceJson.encodeToJsonElement(EcJwk.serializer(), next.jwk))
        }
        return Jose.sign(header(DeviceUploadTrust.ENDORSEMENT_TYP), Jcs.canonicalize(body), false) { es256(pair, it) }
    }

    /** The API's `sign_upload_key` (T5.7): this receipt key vouches for an upload key. */
    fun signUploadKey(kid: String, jwk: EcJwk, alg: String = SessionManifest.Enc.ALG): String {
        val body = buildJsonObject {
            put("org_id", "org-test")
            put("kid", kid)
            put("jwk", FieldVoiceJson.encodeToJsonElement(EcJwk.serializer(), jwk))
            put("alg", alg)
        }
        return Jose.sign(header(DeviceUploadTrust.UPLOAD_KEY_TYP), Jcs.canonicalize(body), false) { es256(pair, it) }
    }

    /** A fresh upload key, signed by this receipt key. */
    fun uploadKey(endorsements: List<String> = emptyList()): UploadKey {
        val jwk = OrgKeyFixture().jwk
        return UploadKey(jwk.thumbprint(), jwk, SessionManifest.Enc.ALG, signUploadKey(jwk.thumbprint(), jwk), endorsements)
    }

    private fun header(typ: String) = buildJsonObject {
        put("alg", "ES256")
        put("typ", typ)
        put("kid", kid)
    }
}

/**
 * The phone and the fake server's defaults for upload tests: one device key and one org key, the org key
 * pinned. Tests about T5.4 swap either for another.
 */
object TestTrust {
    val deviceKey = SoftDeviceKey()
    val orgKey = OrgKeyFixture()

    fun pinned(vararg keys: OrgKeyFixture = arrayOf(orgKey)): ReceiptKeyPins =
        ReceiptKeyPins(MemorySecretStore()).also { pins -> keys.forEach { check(pins.pinAtEnrolment(it.receiptKey) || pins.pinned().isNotEmpty()) } }

    fun phone(pins: ReceiptKeyPins = pinned()): UploadTrust = DeviceUploadTrust(deviceKey, pins)
}
