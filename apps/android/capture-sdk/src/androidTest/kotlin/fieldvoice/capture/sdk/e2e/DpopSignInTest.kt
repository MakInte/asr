package fieldvoice.capture.sdk.e2e

import android.app.Application
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.security.AndroidSecurity
import fieldvoice.security.KeystoreDeviceKey
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.DeviceRegistration
import fieldvoice.sync.api.HeadChunkResult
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
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * T5.1, T5.2 and T5.3: DPoP at the token endpoint and at the API, and key attestation at enrolment, against
 * the dev stack (the realm requires DPoP for `fieldvoice-android`; the dev org requires it at the API; the
 * dev API accepts the emulator's software attestation, FV_ATTESTATION_ALLOW_SOFTWARE).
 *
 * Signs in through the app's [SignInFlow] with proofs from a Keystore `K_dev` (enrolment is itself a DPoP
 * API call), then checks that both slots' access tokens carry `cnf.jkt` = the thumbprint of the key the
 * device registered, that a refresh keeps the binding, that both slots' API calls pass with proofs while the
 * same token sent as a bearer token is refused, that a key attested with a challenge the server never issued
 * can't enrol, and that the refresh token is useless with any other key. Logs how long each proof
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

    private val deviceKey by lazy { KeystoreDeviceKey(app, alias = "fieldvoice.kdev.dpoptest") }
    private val otherKey by lazy { KeystoreDeviceKey(app, alias = "fieldvoice.kdev.dpoptest.other") }
    private val signer by lazy { DpopSigner(deviceKey, onSigned = { signNanos += it }) }

    private fun manager(s: DpopSigner) =
        AuthManager(secrets, TokenEndpoint(http, config.endpoints, config.clientId, SenderConstraint.Dpop(s)))

    private val auth by lazy { manager(signer) }
    private val clients by lazy { ApiClients(config, http, auth) }
    private val enrolment: DeviceEnrolment by lazy {
        DeviceEnrolment(
            store = secrets, read = clients.read, deviceKey = deviceKey,
            info = DeviceInfo(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, "e2e-dpop"),
        )
    }

    @Before fun setUp() {
        val password = args.getString("fvDevPassword")
        assumeTrue("no fvDevPassword: pass the dev realm's password (deploy/.env)", !password.isNullOrEmpty())
        assumeTrue("no API at $origin: deploy/up.sh + adb reverse tcp:8088 tcp:8088", reachable("$origin/healthz"))
        auth.signOut(revoke = false)
        enrolment.forget()
        deviceKey.delete() // the sign-in flow makes it with a fresh server challenge (T5.3)
        otherKey.delete()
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
        assertTrue("the flow made the device key, attested", deviceKey.exists() && deviceKey.attestationChain().isNotEmpty())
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

        // API calls on both slots pass DPoP (an unknown session is 404, past authentication) ...
        val sid = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
        val read = clients.read.getSession(sid)
        assertTrue("read call: $read", read is ApiFailure.Http && read.status == 404)
        val head = clients.upload.headChunk(sid, 1)
        assertTrue("upload call: $head", head is HeadChunkResult.Absent || head is ApiFailure.Http && head.status == 404)
        assertTrue("the API's nonce is kept", (auth.constraint as SenderConstraint.Dpop).apiNonce != null)
        // ... and the same bound token as a bearer token is refused.
        val bearer = Request.Builder().url(config.apiBaseUrl.resolve("sessions/$sid")!!)
            .header("Authorization", "Bearer ${auth.accessToken(TokenSlot.READ)}").build()
        http.newCall(bearer).execute().use {
            assertEquals(401, it.code)
            assertTrue(it.body.string().contains("\"invalid_token\""))
        }

        // T5.3: a key whose attestation carries a challenge the server never issued doesn't enrol.
        otherKey.create("not-from-the-server-0123456789".toByteArray())
        val forged = clients.read.registerDevice(DeviceRegistration(
            installId = UUID.randomUUID().toString(), platform = "android", manufacturer = Build.MANUFACTURER,
            model = Build.MODEL, osSdk = Build.VERSION.SDK_INT, appVersion = "e2e-dpop",
            publicKeySpki = Base64.getEncoder().encodeToString(otherKey.publicKeySpki()),
            attestationChain = otherKey.attestationChain().map(Base64.getEncoder()::encodeToString),
        ))
        assertTrue("forged challenge: $forged", forged is ApiFailure.Http && forged.status == 403 &&
            forged.problem?.code == "attestation_failed" && forged.problem?.reason == "challenge")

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
