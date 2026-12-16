package fieldvoice.app.fieldcrew.auth

import android.content.Context
import android.os.Build
import android.util.Log
import fieldvoice.app.fieldcrew.R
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
import fieldvoice.sync.trust.DeviceUploadTrust
import fieldvoice.sync.trust.ReceiptKeyPins
import fieldvoice.sync.trust.UploadTrust
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The app's sign-in wiring (T2.5), one per process. The API origin comes from `R.string.fv_public_url`
 * (debug: `http://localhost:8088` with `adb reverse tcp:8088 tcp:8088`; point it at the dev tunnel's
 * `FV_PUBLIC_URL` otherwise, deploy/README.md).
 *
 * Hand [clients]`.upload` alone to the uploader in the capture service (12 R6); [clients]`.read` stays in
 * the UI.
 */
class AuthGraph private constructor(context: Context) {
    private val app = context.applicationContext
    val config: AuthConfig = AuthConfig.forDevStack(app.getString(R.string.fv_public_url))
    private val secrets = AndroidSecurity.create(app).secrets
    // The API and token endpoint never redirect; a 3xx would resend the request (and its DPoP proof)
    // elsewhere, so it is an error instead (ApiClients also forces this). The browser sign-in is AppAuth's.
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // Made by the sign-in flow with the server's attestation challenge (T5.3), before the first token request.
    private val deviceKey = KeystoreDeviceKey(app)

    /** Binds both slots' tokens to [deviceKey] (T5.1); the key's thumbprint is what Keycloak puts in `cnf.jkt`. */
    private val dpop = SenderConstraint.Dpop(
        DpopSigner(deviceKey, onSigned = { ns -> Log.d(TAG, "DPoP proof signed in ${ns / 1_000} µs") }),
    )

    val auth = AuthManager(
        store = secrets,
        endpoint = TokenEndpoint(http, config.endpoints, config.clientId, dpop),
        onSignInRequired = { SignInNotifier.post(app) },
    )
    // Every accepted authenticated call resets the read gate's offline lock (T5.6, 10 §6.6).
    val clients = ApiClients(config, http, auth, CaptureSdk.serverContact)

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
        private const val TAG = "FvAuth"

        @Volatile private var instance: AuthGraph? = null

        fun get(context: Context): AuthGraph =
            instance ?: synchronized(this) { instance ?: AuthGraph(context).also { instance = it } }
    }
}
