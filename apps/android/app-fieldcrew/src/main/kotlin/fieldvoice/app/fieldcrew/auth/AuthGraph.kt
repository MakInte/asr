package fieldvoice.app.fieldcrew.auth

import android.content.Context
import android.os.Build
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.EnrolledIdentity
import fieldvoice.security.AndroidSecurity
import fieldvoice.security.KeystoreDeviceKey
import fieldvoice.sync.auth.ApiClients
import fieldvoice.sync.auth.AuthConfig
import fieldvoice.sync.auth.AuthManager
import fieldvoice.sync.auth.DeviceEnrolment
import fieldvoice.sync.auth.EnrolResult
import fieldvoice.sync.auth.DeviceInfo
import fieldvoice.sync.auth.DpopSigner
import fieldvoice.sync.auth.SenderConstraint
import fieldvoice.sync.auth.SignInFlow
import fieldvoice.sync.auth.TokenEndpoint
import fieldvoice.sync.connect.ServerConnection
import fieldvoice.sync.connect.ServerTrust
import fieldvoice.sync.trust.DeviceUploadTrust
import fieldvoice.sync.trust.ReceiptKeyPins
import fieldvoice.sync.trust.RemoteWipe
import fieldvoice.sync.trust.UploadTrust
import fieldvoice.sync.trust.WipeSteps
import fieldvoice.sync.trust.WipeVerifier
import fieldvoice.sync.update.AppReleaseApi
import fieldvoice.sync.update.AppUpdates
import fieldvoice.app.fieldcrew.BuildConfig
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The app's sign-in wiring (T2.5), one per process and server. The server is the appliance chosen at setup
 * ([Connections]: managed configuration, the connect screen, or the debug build's dev stack at
 * `http://localhost:8088` with `adb reverse tcp:8088 tcp:8088`). Every call to it, the token endpoint's
 * included, trusts the platform's CAs plus the connection's pinned certificate (ServerTrust).
 *
 * Hand [clients]`.upload` alone to the uploader in the capture service (12 R6); [clients]`.read` stays in
 * the UI.
 */
class AuthGraph private constructor(context: Context, val connection: ServerConnection) {
    private val app = context.applicationContext
    val config: AuthConfig = connection.authConfig
    private val secrets = AndroidSecurity.create(app).secrets
    // The API and token endpoint never redirect; a 3xx would resend the request (and its DPoP proof)
    // elsewhere, so it is an error instead (ApiClients also forces this). The browser sign-in is AppAuth's.
    internal val http = ServerTrust.apply(OkHttpClient.Builder(), connection)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // Made by the sign-in flow with the server's attestation challenge (T5.3), before the first token request.
    private val deviceKey = KeystoreDeviceKey(app)

    /** Binds both slots' tokens to [deviceKey] (T5.1); the key's thumbprint is what Keycloak puts in `cnf.jkt`. */
    private val dpop = SenderConstraint.Dpop(
        DpopSigner(deviceKey, onSigned = { ns -> CaptureSdk.telemetry.debug("dpop_signed", mapOf("us" to ns / 1_000)) }),
    )

    val auth = AuthManager(
        store = secrets,
        endpoint = TokenEndpoint(http, config.endpoints, config.clientId, dpop),
        onSignInRequired = { SignInNotifier.post(app) },
    )
    // Every accepted authenticated call resets the read gate's offline lock (T5.6, 10 §6.6).
    // A revoked device's wipe order rides any refused call (T8.19): DeviceWipe verifies it before erasing.
    val clients = ApiClients(config, http, auth, CaptureSdk.serverContact, wipes = { DeviceWipe.order(app, it) })

    /** Rscribe T8.11: a newer build of this app on the appliance, kept app-private until installed. */
    val updates = AppUpdates(File(app.noBackupFilesDir, "updates"), { AppReleaseApi.of(clients.read) }, BuildConfig.VERSION_CODE.toLong())

    /** The org receipt key pinned at enrolment, and those it endorsed since (T5.4). */
    private val receiptPins = ReceiptKeyPins(secrets)

    val enrolment: DeviceEnrolment = DeviceEnrolment(
        store = secrets,
        read = clients.read,
        deviceKey = deviceKey,
        pins = receiptPins,
        info = DeviceInfo(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            osSdk = Build.VERSION.SDK_INT,
            appVersion = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "0",
        ),
    )

    fun signInFlow() = SignInFlow(auth, enrolment)

    /** The remote wipe (T8.19): obeyed only if the pinned org key signed it for this device and its key. */
    internal fun remoteWipe(steps: WipeSteps): RemoteWipe = RemoteWipe(
        WipeVerifier(receiptPins, deviceKey, enrolment::deviceId, enrolment::installId),
        deviceKey,
        steps,
        log = { CaptureSdk.telemetry.event("remote_wipe", mapOf("step" to it)) },
    )

    /** For `CaptureSdkConfig.uploadTrust`: null until the device key exists and a receipt key is pinned. */
    fun uploadTrust(): UploadTrust? =
        if (deviceKey.exists() && receiptPins.pinned().isNotEmpty()) DeviceUploadTrust(deviceKey, receiptPins) else null

    /** For `CaptureSdkConfig.enrolment`: the signed-in user and server device id, if both exist. */
    fun enrolledIdentity(): EnrolledIdentity? {
        val device = enrolment.deviceId() ?: return null
        val user = enrolment.enrolledSubject() ?: return null
        return EnrolledIdentity(userId = user, deviceId = device)
    }


    /**
     * Online re-auth for the read gate's offline lock (T5.6, 10 §6.6): registers this install again
     * (idempotent, `POST /devices` → 200), which records server contact when it succeeds. Blocking.
     */
    fun checkIn(): Boolean {
        val subject = enrolment.enrolledSubject() ?: return false
        return enrolment.enrol(subject) is EnrolResult.Enrolled
    }

    companion object {
        @Volatile private var instance: AuthGraph? = null

        /** The wiring for the server in force, or null before one is chosen (the connect screen comes first). */
        fun get(context: Context): AuthGraph? = instance ?: synchronized(this) {
            instance ?: Connections.current(context)?.let { AuthGraph(context, it.connection) }?.also { instance = it }
        }

        /** After the server changed (or may have: a new managed configuration): the next [get] builds it again. */
        fun reset() = synchronized(this) { instance = null }
    }
}
