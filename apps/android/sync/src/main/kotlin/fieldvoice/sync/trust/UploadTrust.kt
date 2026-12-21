package fieldvoice.sync.trust

import fieldvoice.core.model.Jcs
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.security.DeviceKey
import fieldvoice.core.security.SecretStore
import fieldvoice.sync.api.FinalizeReceipt
import fieldvoice.sync.api.ReceiptKey
import fieldvoice.sync.api.SignedConfig
import fieldvoice.sync.api.SignedReceipt
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.security.MessageDigest

/**
 * What binds an upload to this device and the server's answer to the org (plan 13 T5.4, 10 §6.4, 12 R4).
 *
 * - [signManifest]: the device key `K_dev` signs the sealed manifest. The server checks it against the
 *   key this install enrolled with, so a manifest is accepted only from the phone that recorded it.
 * - [verifyReceipt]: the finalize receipt must be signed by the org key pinned at enrolment, or by a key
 *   the pinned one endorsed (a rotation); any other signer is rejected. Only the signed payload counts.
 * - [verifyConfig]: the effective settings (`getConfig`) are signed the same way; only a verified payload
 *   turns anything on.
 */
interface UploadTrust {
    /** A detached ES256 JWS (RFC 7515 Appendix F) over [manifest]'s RFC 8785 bytes as the API receives them. */
    fun signManifest(manifest: SessionManifest): String

    fun verifyReceipt(receipt: FinalizeReceipt): ReceiptVerdict

    /**
     * A detached ES256 JWS, typ `fv-photo+jws`, over a photo manifest's RFC 8785 bytes (plan 3.4, T6.10). Its
     * own typ, so a photo's signature can't pass for a Session's. Only the device key can make one.
     */
    fun signPhotoManifest(jcs: ByteArray): String = throw UnsupportedOperationException("no device key to sign photos with")

    fun verifyConfig(jws: String): ConfigVerdict = ConfigVerdict.Rejected("config verification not supported")
}

sealed interface ConfigVerdict {
    data class Verified(val config: SignedConfig) : ConfigVerdict
    data class Rejected(val reason: String) : ConfigVerdict
}

sealed interface ReceiptVerdict {
    data class Verified(val receipt: SignedReceipt) : ReceiptVerdict
    data class Rejected(val reason: String) : ReceiptVerdict
}

/** The manifest's bytes as signed and as the server hashes them: JCS of the JSON the request carries. */
fun manifestJcs(manifest: SessionManifest): ByteArray =
    Jcs.canonicalize(FieldVoiceJson.encodeToJsonElement(SessionManifest.serializer(), manifest))

fun manifestSha256(manifest: SessionManifest): String =
    MessageDigest.getInstance("SHA-256").digest(manifestJcs(manifest)).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/**
 * The org receipt keys this install trusts, in [store]: the one from enrolment, then each rotation it
 * followed. Kept until [clear] (sign-out with purge), so receipts signed by an older key still verify.
 */
class ReceiptKeyPins(private val store: SecretStore) {
    private val json = Json { ignoreUnknownKeys = true }
    private val list = ListSerializer(ReceiptKey.serializer())

    @Synchronized
    fun pinned(): List<ReceiptKey> = try {
        store.get(KEY)?.let { json.decodeFromString(list, it) }.orEmpty()
    } catch (e: SerializationException) {
        emptyList()
    }

    /**
     * Pins the enrolment's key if none is pinned. Once one is, enrolment never replaces it: a different key
     * is trusted only through an endorsement chain ([pinEndorsed]), so a rotation is never silent.
     */
    @Synchronized
    fun pinAtEnrolment(key: ReceiptKey): Boolean {
        if (key.jwk.thumbprint() != key.kid) return false
        if (pinned().isNotEmpty()) return pinned().any { it.kid == key.kid }
        store.put(KEY, json.encodeToString(list, listOf(key)))
        return true
    }

    /**
     * The receipt key [kid]: a pinned one, or one reached from the newest pinned key through [endorsements],
     * each signed by the key before it (every key on the way is pinned). Throws [JoseException] otherwise.
     */
    fun resolve(kid: String, endorsements: List<String>): ReceiptKey {
        val pinned = pinned()
        if (pinned.isEmpty()) throw JoseException("no receipt key pinned (enrol again)")
        pinned.firstOrNull { it.kid == kid }?.let { return it }
        val from = pinned.last()
        var current = from
        val seen = mutableSetOf(from.kid)
        while (current.kid != kid) {
            val next = endorsements.firstNotNullOfOrNull { e ->
                if (Jose.header(e)["kid"]?.jsonPrimitive?.contentOrNull != current.kid) return@firstNotNullOfOrNull null
                val body = json.decodeFromString(Endorsement.serializer(), Jose.verify(e, current.jwk, DeviceUploadTrust.ENDORSEMENT_TYP).decodeToString())
                if (body.jwk.thumbprint() != body.kid) throw JoseException("endorsed kid is not its key's thumbprint")
                ReceiptKey(body.kid, body.jwk)
            } ?: throw JoseException("receipt key $kid is not endorsed by the pinned key ${from.kid}")
            if (!seen.add(next.kid)) throw JoseException("endorsement loop")
            pinEndorsed(next)
            current = next
        }
        return current
    }

    @kotlinx.serialization.Serializable
    private data class Endorsement(val kid: String, val jwk: EcJwk)

    @Synchronized
    internal fun pinEndorsed(key: ReceiptKey) {
        val now = pinned()
        if (now.none { it.kid == key.kid }) store.put(KEY, json.encodeToString(list, now + key))
    }

    fun clear() = store.remove(KEY)

    companion object {
        private const val KEY = "receipt.keys"
    }
}

class DeviceUploadTrust(private val key: DeviceKey, private val pins: ReceiptKeyPins) : UploadTrust {
    override fun signManifest(manifest: SessionManifest): String {
        val header = buildJsonObject {
            put("alg", "ES256")
            put("typ", MANIFEST_TYP)
        }
        return Jose.sign(header, manifestJcs(manifest), detached = true, sign = key::signEs256)
    }

    override fun signPhotoManifest(jcs: ByteArray): String {
        val header = buildJsonObject {
            put("alg", "ES256")
            put("typ", PHOTO_TYP)
        }
        return Jose.sign(header, jcs, detached = true, sign = key::signEs256)
    }

    override fun verifyReceipt(receipt: FinalizeReceipt): ReceiptVerdict {
        val jws = receipt.jws ?: return ReceiptVerdict.Rejected("the receipt is unsigned")
        val pinned = try {
            pins.pinned()
        } catch (e: IOException) {
            return ReceiptVerdict.Rejected("pinned keys unreadable: ${e.message}")
        }
        if (pinned.isEmpty()) return ReceiptVerdict.Rejected("no receipt key pinned (enrol again)")
        return try {
            val kid = Jose.header(jws)["kid"]?.jsonPrimitive?.contentOrNull ?: throw JoseException("no kid")
            val signer = pins.resolve(kid, receipt.endorsements)
            val payload = Jose.verify(jws, signer.jwk, RECEIPT_TYP)
            ReceiptVerdict.Verified(json.decodeFromString(SignedReceipt.serializer(), payload.decodeToString()))
        } catch (e: JoseException) {
            ReceiptVerdict.Rejected("receipt signature: ${e.message}")
        } catch (e: IllegalArgumentException) { // SerializationException included
            ReceiptVerdict.Rejected("receipt payload: ${e.message}")
        }
    }

    /** Signed by a pinned receipt key (a rotation is learned from receipts, which carry the endorsements). */
    override fun verifyConfig(jws: String): ConfigVerdict = try {
        val kid = Jose.header(jws)["kid"]?.jsonPrimitive?.contentOrNull ?: throw JoseException("no kid")
        val payload = Jose.verify(jws, pins.resolve(kid, emptyList()).jwk, CONFIG_TYP)
        ConfigVerdict.Verified(json.decodeFromString(SignedConfig.serializer(), payload.decodeToString()))
    } catch (e: JoseException) {
        ConfigVerdict.Rejected("config signature: ${e.message}")
    } catch (e: IOException) {
        ConfigVerdict.Rejected("pinned keys unreadable: ${e.message}")
    } catch (e: IllegalArgumentException) {
        ConfigVerdict.Rejected("config payload: ${e.message}")
    }

    companion object {
        const val MANIFEST_TYP = "fv-manifest+jws"
        const val PHOTO_TYP = "fv-photo+jws"
        const val CONFIG_TYP = "fv-config-effective+jws"
        const val RECEIPT_TYP = "fv-receipt+jws"
        const val ENDORSEMENT_TYP = "fv-receipt-key+jws"
        const val UPLOAD_KEY_TYP = "fv-upload-key+jws"
        private val json = FieldVoiceJson
    }
}
