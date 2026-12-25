package fieldvoice.sync.auth

import fieldvoice.core.security.DeviceKey
import fieldvoice.core.security.SecretStore
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.DeviceRegistration
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.trust.ReceiptKeyPins
import fieldvoice.sync.trust.UploadKeyPins
import java.io.IOException
import java.util.Base64
import java.util.UUID

/** What the phone says about itself at enrolment (`DeviceRegistration` minus the key). */
data class DeviceInfo(val manufacturer: String, val model: String, val osSdk: Int, val appVersion: String)

sealed interface EnrolResult {
    data class Enrolled(val deviceId: String) : EnrolResult

    /** Retry later (network, 5xx, token endpoint down). */
    data class Retry(val reason: String) : EnrolResult

    /** Needs a person: signed out, install owned by another user, revoked device. */
    data class Refused(val code: String, val reason: String) : EnrolResult
}

/**
 * Device registration (`POST /devices`, 09 §2.1) with the read slot. The install id is random, made once
 * and kept in [store]; the server is idempotent on it, so re-running enrolment is safe. The device key's
 * public key and attestation chain go with it, so the server can bind DPoP proofs to this device later
 * (11 §3.4) without a new enrolment.
 *
 * Enrolment belongs to a user: [enrol] for another user than [enrolledSubject] is refused by the server
 * (`device_not_owned`), and so is an install revoked by an admin.
 *
 * Key attestation (T5.3): [ensureKey] makes the device key, before sign-in, with a challenge from the
 * server in its attestation certificate. The server refuses an enrolment whose chain doesn't verify
 * (`attestation_failed`) unless an admin allowed this install id.
 */
class DeviceEnrolment(
    private val store: SecretStore,
    private val read: ReadClient,
    private val deviceKey: DeviceKey,
    private val info: DeviceInfo,
    /** The org receipt key from the registration answer is pinned here (T5.4, 12 R4). */
    private val pins: ReceiptKeyPins = ReceiptKeyPins(store),
    /** The org upload key, if the answer has one and the pinned receipt key signed it (T5.7). */
    private val uploadPins: UploadKeyPins = UploadKeyPins(store, pins),
    private val log: (String) -> Unit = {},
) {
    /** Random per install; never derived from hardware ids. */
    @Synchronized
    fun installId(): String = store.get(INSTALL_ID) ?: UUID.randomUUID().toString().also { store.put(INSTALL_ID, it) }

    /** The server's id for this install, or null before enrolment. */
    fun deviceId(): String? = runCatching { store.get(DEVICE_ID) }.getOrNull()

    /** Who the device was enrolled for (Keycloak `sub`). */
    fun enrolledSubject(): String? = runCatching { store.get(DEVICE_SUBJECT) }.getOrNull()

    /**
     * Makes the device key with a fresh server challenge when there is none yet; null once the key exists.
     * Blocking (one unauthenticated GET). Call before the first token request: that request's DPoP proof is
     * signed with the key, which binds the tokens to it.
     */
    @Synchronized
    fun ensureKey(): EnrolResult? {
        if (deviceKey.exists()) return null
        return when (val r = read.attestationChallenge()) {
            is ApiResult.Ok -> {
                val challenge = try {
                    B64URL.decode(r.value.challenge)
                } catch (e: IllegalArgumentException) {
                    return EnrolResult.Retry("unexpected challenge: ${e.message}")
                }
                try {
                    deviceKey.create(challenge)
                    null
                } catch (e: IllegalStateException) {
                    EnrolResult.Refused("device_key", "this phone couldn't make its device key: ${e.message}")
                }
            }
            is ApiFailure -> failure(r)
        }
    }

    /** Registers (or confirms) this install for [subject], the signed-in user. Blocking. */
    @Synchronized
    fun enrol(subject: String): EnrolResult {
        val registration = try {
            DeviceRegistration(
                installId = installId(),
                platform = "android",
                manufacturer = info.manufacturer.take(200),
                model = info.model.take(200),
                osSdk = info.osSdk,
                appVersion = info.appVersion.take(100),
                publicKeySpki = B64.encodeToString(deviceKey.publicKeySpki()),
                attestationChain = deviceKey.attestationChain().takeIf { it.isNotEmpty() }?.map(B64::encodeToString),
            )
        } catch (e: IOException) {
            return EnrolResult.Retry("local store: ${e.message}")
        }
        return when (val r = read.registerDevice(registration, idempotencyKey = registration.installId)) {
            is ApiResult.Ok -> try {
                // The first enrolment pins the key; later ones never replace it (only an endorsed rotation does).
                r.value.receiptKey?.let { pins.pinAtEnrolment(it) }
                // A newer upload key replaces the old one only if it verifies; otherwise the old one stays.
                r.value.uploadKey?.let { k -> uploadPins.pin(k)?.let { log("upload key ${k.kid} refused: $it") } }
                store.put(DEVICE_ID, r.value.deviceId)
                store.put(DEVICE_SUBJECT, subject)
                EnrolResult.Enrolled(r.value.deviceId)
            } catch (e: IOException) {
                EnrolResult.Retry("local store: ${e.message}")
            }
            is ApiFailure -> failure(r)
        }
    }

    private fun failure(r: ApiFailure): EnrolResult = when (r) {
        is ApiFailure.Http -> when {
            r.retryable -> EnrolResult.Retry("HTTP ${r.status}")
            // The attestation reason (software, wrong_app …) is what a person can act on, not the admin command.
            r.problem?.code == ATTESTATION_FAILED -> EnrolResult.Refused(ATTESTATION_FAILED, r.problem.reason ?: "unknown")
            else -> EnrolResult.Refused(r.problem?.code ?: "http_${r.status}", r.problem?.detail ?: r.problem?.title ?: "HTTP ${r.status}")
        }
        is ApiFailure.Network -> EnrolResult.Retry(r.cause.message ?: "network")
        is ApiFailure.AuthRequired -> EnrolResult.Refused("unauthenticated", "sign in again")
        ApiFailure.NoCredential -> EnrolResult.Refused("unauthenticated", "not signed in")
        is ApiFailure.BadResponse -> EnrolResult.Retry("unexpected answer: ${r.message}")
    }

    /**
     * Forgets the server's device id and the pinned receipt and upload keys (sign-out with purge). The install id stays:
     * the server keys on it.
     */
    fun forget() {
        store.remove(DEVICE_ID)
        store.remove(DEVICE_SUBJECT)
        pins.clear()
        uploadPins.clear()
    }

    companion object {
        const val ATTESTATION_FAILED = "attestation_failed"

        /** Whether [store] holds a registration, without building the enrolment (the server choice is fixed then). */
        fun registered(store: SecretStore): Boolean = runCatching { store.get(DEVICE_ID) }.getOrNull() != null
        private const val INSTALL_ID = "device.install_id"
        private const val DEVICE_ID = "device.id"
        private const val DEVICE_SUBJECT = "device.subject"
        private val B64: Base64.Encoder = Base64.getEncoder()
        private val B64URL: Base64.Decoder = Base64.getUrlDecoder()
    }
}
