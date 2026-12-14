package fieldvoice.app.fieldcrew.auth

import android.content.Context
import android.os.Build
import android.util.Log
import fieldvoice.app.fieldcrew.R
import fieldvoice.capture.sdk.EnrolledIdentity
import fieldvoice.security.AndroidSecurity
import fieldvoice.security.KeystoreDeviceKey
import fieldvoice.sync.auth.ApiClients
import fieldvoice.sync.auth.AuthConfig
import fieldvoice.sync.auth.AuthManager
import fieldvoice.sync.auth.DeviceEnrolment
import fieldvoice.sync.auth.DeviceInfo
import fieldvoice.sync.auth.DpopSigner
import fieldvoice.sync.auth.SenderConstraint
import fieldvoice.sync.auth.SignInFlow
import fieldvoice.sync.auth.TokenEndpoint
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
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // Until the server issues enrolment challenges (10 §6.1 step 1), the attestation challenge is the
    // random install id: it ties the chain to this registration, not to a fresh server nonce.
    private val deviceKey = KeystoreDeviceKey(app) { installIdBytes() }

    /** Binds both slots' tokens to [deviceKey] (T5.1); the key's thumbprint is what Keycloak puts in `cnf.jkt`. */
    private val dpop = SenderConstraint.Dpop(
        DpopSigner(deviceKey, onSigned = { ns -> Log.d(TAG, "DPoP proof signed in ${ns / 1_000} µs") }),
    )

    val auth = AuthManager(
        store = secrets,
        endpoint = TokenEndpoint(http, config.endpoints, config.clientId, dpop),
        onSignInRequired = { SignInNotifier.post(app) },
    )
    val clients = ApiClients(config, http, auth)

    val enrolment: DeviceEnrolment = DeviceEnrolment(
        store = secrets,
        read = clients.read,
        deviceKey = deviceKey,
        info = DeviceInfo(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            osSdk = Build.VERSION.SDK_INT,
            appVersion = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "0",
        ),
    )

    fun signInFlow() = SignInFlow(auth, enrolment)

    /** For `CaptureSdkConfig.enrolment`: the signed-in user and server device id, if both exist. */
    fun enrolledIdentity(): EnrolledIdentity? {
        val device = enrolment.deviceId() ?: return null
        val user = enrolment.enrolledSubject() ?: return null
        return EnrolledIdentity(userId = user, deviceId = device)
    }

    private fun installIdBytes(): ByteArray = enrolment.installId().toByteArray()

    companion object {
        private const val TAG = "FvAuth"

        @Volatile private var instance: AuthGraph? = null

        fun get(context: Context): AuthGraph =
            instance ?: synchronized(this) { instance ?: AuthGraph(context).also { instance = it } }
    }
}
