package fieldvoice.sync.trust

import fieldvoice.core.model.Jcs
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.security.DeviceKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec

/**
 * A wipe the server ordered (10 §6.6, T8.19): the signed command as a refused call or the device stream's
 * end frame carries it (`wipe`), and the endorsements that lead from the pinned receipt key to its signer.
 */
@Serializable
data class WipeOrder(val wipe: String, val endorsements: List<String> = emptyList())

/** The command's payload (services/api `revocation.order_wipe`). [jkt] is null for a device with no DPoP key. */
@Serializable
data class WipeCommand(
    val cmd: String,
    @SerialName("org_id") val orgId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("install_id") val installId: String? = null,
    val jkt: String? = null,
    @SerialName("issued_at") val issuedAt: String,
)

/**
 * Checks a [WipeOrder] before anything is erased. A wipe is obeyed only when:
 * - it is an ES256 JWS, typ `fv-wipe+jws`, by the org receipt key pinned at enrolment or one it endorsed
 *   (the same chain receipts follow; a key the phone never trusted can't erase it);
 * - it names this enrolment: its device id, its install id and the thumbprint of this phone's device key.
 *
 * So a command captured from one phone can't wipe another, and a server that was never this phone's can't
 * wipe it either. Anything else throws [JoseException] and the phone keeps its data.
 */
class WipeVerifier(
    private val pins: ReceiptKeyPins,
    private val deviceKey: DeviceKey,
    private val deviceId: () -> String?,
    private val installId: () -> String?,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun verify(order: WipeOrder): WipeCommand {
        val kid = Jose.header(order.wipe)["kid"]?.jsonPrimitive?.contentOrNull ?: throw JoseException("wipe has no kid")
        val key = pins.resolve(kid, order.endorsements)
        val payload = Jose.verify(order.wipe, key.jwk, TYP)
        val command = try {
            json.decodeFromString(WipeCommand.serializer(), payload.decodeToString())
        } catch (e: SerializationException) {
            throw JoseException("wipe payload is not a command")
        } catch (e: IllegalArgumentException) {
            throw JoseException("wipe payload is not a command")
        }
        if (command.cmd != "wipe") throw JoseException("not a wipe command")
        val mine = deviceId() ?: throw JoseException("this phone is not enrolled")
        if (command.deviceId != mine) throw JoseException("wipe is for another device")
        if (command.installId != null && command.installId != installId()) throw JoseException("wipe is for another install")
        if (command.jkt != null) {
            if (!deviceKey.exists()) throw JoseException("no device key to match the wipe against")
            if (command.jkt != thumbprint(deviceKey)) throw JoseException("wipe is for another device key")
        }
        return command
    }

    companion object {
        const val TYP = "fv-wipe+jws"
        const val ACK_TYP = "fv-wipe-ack+jws"

        /** RFC 7638 thumbprint of [key]'s public key, as the server stored it (`device.jkt`). */
        fun thumbprint(key: DeviceKey): String {
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(key.publicKeySpki())) as ECPublicKey
            fun c(v: java.math.BigInteger) = Jose.b64(v.toByteArray().dropWhile { it == 0.toByte() }.toByteArray().let { ByteArray(32 - it.size) + it })
            return EcJwk(x = c(pub.w.affineX), y = c(pub.w.affineY)).thumbprint()
        }
    }
}

/**
 * The phone's receipt for a wipe (`POST /devices/wipe-acks`): signed by the device key before the key is
 * deleted, so the server can tell the admin the phone really erased itself. It names the command by hash
 * and holds nothing else: no user, no session, no content.
 */
object WipeAck {
    fun sign(order: WipeOrder, command: WipeCommand, wipedAt: String, key: DeviceKey): String {
        val claims = buildJsonObject {
            put("cmd", "wipe_ack")
            put("org_id", command.orgId)
            put("device_id", command.deviceId)
            put("command_sha256", sha256Hex(order.wipe))
            put("wiped_at", wipedAt)
        }
        val header = buildJsonObject {
            put("alg", "ES256")
            put("typ", WipeVerifier.ACK_TYP)
        }
        return Jose.sign(header, Jcs.canonicalize(claims), false, key::signEs256)
    }

    /** The JSON body `postWipeAck` takes. */
    fun body(ack: String): String = FieldVoiceJson.encodeToString(Body.serializer(), Body(ack))

    fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Serializable
    private data class Body(val ack: String)
}

/**
 * Hears every API answer for the wipe a revoked device is refused with (403 `device_revoked` carrying
 * `wipe`, T8.19) and hands it to [onWipe], whichever call it was: an upload, a fetch, the stream. The body
 * is peeked, so the caller still reads its own failure. Nothing is erased here: [onWipe] verifies first.
 */
class RevocationWatch(private val onWipe: (WipeOrder) -> Unit) : Interceptor {
    private val json = Json { ignoreUnknownKeys = true }

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code == 403 && response.header("Content-Type").orEmpty().contains("json")) {
            orderIn(response.peekBody(MAX_BODY).string())?.let(onWipe)
        }
        return response
    }

    /** The order in a problem body, if it is a `device_revoked` that carries one. */
    fun orderIn(body: String): WipeOrder? = try {
        json.decodeFromString(Refusal.serializer(), body).takeIf { it.code == "device_revoked" && it.wipe != null }
            ?.let { WipeOrder(it.wipe!!, it.endorsements.orEmpty()) }
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    @Serializable
    private data class Refusal(val code: String? = null, val wipe: String? = null, val endorsements: List<String>? = null)

    private companion object {
        const val MAX_BODY = 64L * 1024
    }
}

/**
 * Sends a [WipeAck] (`POST /devices/wipe-acks`). Unauthenticated: by then the phone's tokens are gone, and
 * the device key's signature is the proof. [send] is true when nothing is left to do (204, or the server
 * refusing it for good: 4xx); false when it should be tried again (network, 5xx, 429).
 */
class WipeAckClient(private val http: OkHttpClient) {
    fun send(apiBase: HttpUrl, ack: String): Boolean {
        val url = apiBase.newBuilder().addPathSegments("devices/wipe-acks").build()
        val request = Request.Builder().url(url).post(WipeAck.body(ack).toRequestBody(JSON)).build()
        return try {
            http.newBuilder().followRedirects(false).followSslRedirects(false).build().newCall(request).execute().use {
                it.code in 200..299 || (it.code in 400..499 && it.code != 408 && it.code != 429)
            }
        } catch (e: IOException) {
            false
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}

/** What a [RemoteWipe] does on this phone, step by step (08 `RemoteWipe`, 10 §6.6). Each may throw; the rest still run. */
interface WipeSteps {
    /** End the shift: the microphone off, the capture service gone. */
    fun stopCapture()

    /** Cancel every queued upload, fetch and outbox job. */
    fun cancelWork()

    /** Delete the database, files, caches and preferences: everything the app keeps. */
    fun eraseData()

    /** Delete every Keystore key: the device key, wrapping keys, SQLCipher and read-gate keys. */
    fun eraseKeys()

    /** Send the ack; true when nothing is left to do ([WipeAckClient.send]). */
    fun sendAck(ack: String): Boolean

    /** Keep an unsent ack (server address and the signed ack only) to send at the next start. */
    fun keepAck(ack: String)

    /** Content-free record and notice, then back to the connect screen. */
    fun finish(command: WipeCommand)
}

/**
 * Obeys a verified wipe (T8.19), in the order 08 gives: stop the shift, cancel work, delete data, then the
 * keys. The ack is signed after the data is gone and before the device key is. A wipe that doesn't verify
 * erases nothing; a second order while one runs is ignored.
 */
class RemoteWipe(
    private val verifier: WipeVerifier,
    private val deviceKey: DeviceKey,
    private val steps: WipeSteps,
    private val nowIso: () -> String = { java.time.Instant.now().toString() },
    private val log: (String) -> Unit = {},
) {
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    sealed interface Outcome {
        data class Rejected(val reason: String) : Outcome
        data object AlreadyWiping : Outcome
        data class Wiped(val acknowledged: Boolean) : Outcome
    }

    fun execute(order: WipeOrder): Outcome {
        val command = try {
            verifier.verify(order)
        } catch (e: JoseException) {
            log("wipe refused: ${e.message}")
            return Outcome.Rejected(e.message ?: "invalid")
        }
        if (!started.compareAndSet(false, true)) return Outcome.AlreadyWiping
        log("wipe verified: erasing")
        step("stop capture", steps::stopCapture)
        step("cancel work", steps::cancelWork)
        step("erase data", steps::eraseData)
        val ack = runCatching { WipeAck.sign(order, command, nowIso(), deviceKey) }.onFailure { log("ack not signed: ${it.javaClass.simpleName}") }.getOrNull()
        step("erase keys", steps::eraseKeys)
        val sent = ack != null && runCatching { steps.sendAck(ack) }.getOrDefault(false)
        if (ack != null && !sent) step("keep ack") { steps.keepAck(ack) }
        step("finish") { steps.finish(command) }
        return Outcome.Wiped(acknowledged = sent)
    }

    private fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            log("wipe step '$name' failed: ${e.javaClass.simpleName}")
        }
    }
}
