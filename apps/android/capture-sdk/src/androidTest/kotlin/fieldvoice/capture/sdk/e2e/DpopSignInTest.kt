package fieldvoice.capture.sdk.e2e

import android.app.Application
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.security.AndroidSecurity
import fieldvoice.security.KeystoreDeviceKey
import fieldvoice.sync.auth.ApiClients
import fieldvoice.sync.auth.AuthConfig
import fieldvoice.sync.auth.AuthManager
import fieldvoice.sync.auth.AuthState
import fieldvoice.sync.auth.DeviceEnrolment
import fieldvoice.sync.auth.DeviceInfo
import fieldvoice.sync.auth.DpopSigner
import fieldvoice.sync.auth.SenderConstraint
import fieldvoice.sync.auth.SignInFlow
import fieldvoice.sync.auth.TokenEndpoint
import fieldvoice.sync.auth.TokenSlot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * T5.1: DPoP at the token endpoint, against the dev realm (which requires DPoP for `fieldvoice-android`).
 *
 * Signs in through the app's [SignInFlow] with proofs from a Keystore `K_dev`, then checks that both
 * slots' access tokens carry `cnf.jkt` = the thumbprint of the key the device registered, that a refresh
 * keeps the binding, and that the refresh token is useless with any other key. Logs how long each proof
 * signature took ("DpopSignIn" in logcat, tag System.out): 10 §13 wants TEE vs StrongBox numbers, so the
 * emulator's figure is only a placeholder for the [HW] one.
 *
 * Run (from apps/android, stack up, `adb reverse tcp:8088 tcp:8088`):
 *
 *     ./gradlew :capture-sdk:connectedDebugAndroidTest -Pksp.incremental=false \
 *       -Pandroid.testInstrumentationRunnerArguments.class=fieldvoice.capture.sdk.e2e.DpopSignInTest \
 *       -Pandroid.testInstrumentationRunnerArguments.fvDevPassword="$FV_DEV_PASSWORD"
 *
 * Without the password or the stack it skips with the reason.
 */
@RunWith(AndroidJUnit4::class)
class DpopSignInTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val args = InstrumentationRegistry.getArguments()
    private val origin = args.getString("fvPublicUrl") ?: "http://localhost:8088"
    private val config = AuthConfig.forDevStack(origin)
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val secrets by lazy { AndroidSecurity.create(app).secrets }
    private val signNanos = CopyOnWriteArrayList<Long>()

    private val deviceKey by lazy { KeystoreDeviceKey(app, alias = "fieldvoice.kdev.dpoptest") { enrolment.installId().toByteArray() } }
    private val otherKey by lazy { KeystoreDeviceKey(app, alias = "fieldvoice.kdev.dpoptest.other") { ByteArray(16) } }
    private val signer by lazy { DpopSigner(deviceKey, onSigned = { signNanos += it }) }

    private fun manager(s: DpopSigner) =
        AuthManager(secrets, TokenEndpoint(http, config.endpoints, config.clientId, SenderConstraint.Dpop(s)))

    private val auth by lazy { manager(signer) }
    private val enrolment: DeviceEnrolment by lazy {
        DeviceEnrolment(
            store = secrets, read = ApiClients(config, http, auth).read, deviceKey = deviceKey,
            info = DeviceInfo(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, "e2e-dpop"),
        )
    }

    @Before fun setUp() {
        val password = args.getString("fvDevPassword")
        assumeTrue("no fvDevPassword: pass the dev realm's password (deploy/.env)", !password.isNullOrEmpty())
        assumeTrue("no API at $origin: deploy/up.sh + adb reverse tcp:8088 tcp:8088", reachable("$origin/healthz"))
        auth.signOut(revoke = false)
        enrolment.forget()
    }

    @After fun tearDown() {
        runCatching { auth.signOut(revoke = true) }
        runCatching { enrolment.forget() }
        deviceKey.delete()
        otherKey.delete()
    }

    @Test fun signInBindsBothSlotsToTheDeviceKey() {
        val login = KeycloakLogin(config, args.getString("fvUser") ?: "worker", args.getString("fvDevPassword")!!)
        val flow = SignInFlow(auth, enrolment)
        var step = flow.start()
        repeat(4) {
            val b = step as? SignInFlow.Step.Browser ?: return@repeat
            step = flow.onBrowserResult(b, login.authorize(b.slot.scope, b.silent))
        }
        assertTrue("sign-in ended in $step", step is SignInFlow.Step.Done)

        // The key the server registered at enrolment is the key the tokens are bound to.
        val registered = DpopSigner(deviceKey).thumbprint
        assertEquals(signer.thumbprint, registered)
        for (slot in TokenSlot.entries) {
            val first = auth.accessToken(slot) ?: error("no $slot token")
            assertEquals("$slot access token cnf.jkt", registered, jkt(first))
            // A refresh (Keycloak rotates the refresh token) keeps the binding.
            val refreshed = auth.onUnauthorized(slot, first) ?: error("$slot refresh failed")
            assertNotEquals(first, refreshed)
            assertEquals("$slot refreshed cnf.jkt", registered, jkt(refreshed))
        }

        // The stored refresh token is useless with another key: Keycloak refuses it and the slot is dropped.
        val thief = manager(DpopSigner(otherKey))
        assertNull(thief.accessToken(TokenSlot.UPLOAD))
        val state = thief.state.value
        assertTrue("state after a foreign-key refresh: $state", state is AuthState.SignInRequired && state.slot == TokenSlot.UPLOAD)

        val micros = signNanos.map { it / 1_000 }.sorted()
        println("DpopSignIn: ${micros.size} proofs signed by K_dev on ${Build.MODEL} (API ${Build.VERSION.SDK_INT}); " +
            "median ${micros[micros.size / 2]} µs, max ${micros.last()} µs")
    }

    private fun jkt(accessToken: String): String? {
        val claims: JsonObject = Json.parseToJsonElement(
            Base64.getUrlDecoder().decode(accessToken.split('.')[1]).decodeToString(),
        ).jsonObject
        return claims["cnf"]?.jsonObject?.get("jkt")?.jsonPrimitive?.content
    }

    private fun reachable(url: String) = runCatching {
        http.newCall(Request.Builder().url(url).build()).execute().use { it.isSuccessful }
    }.getOrDefault(false)
}
