package fieldvoice.sync.auth

import fieldvoice.core.security.DeviceKey
import fieldvoice.core.security.MemorySecretStore
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import java.net.URLDecoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.TimeUnit

/** An unsigned JWT-shaped token; the phone only reads claims (the server verifies). */
fun jwt(sub: String, scope: String, n: Int = 0): String {
    fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
    return b64("""{"alg":"RS256"}""") + "." + b64("""{"sub":"$sub","scope":"$scope","n":$n}""") + ".sig"
}

fun tokenJson(sub: String, scope: String, refresh: String?, n: Int = 0, expiresIn: Long = 600) =
    """{"access_token":"${jwt(sub, scope, n)}","token_type":"Bearer","expires_in":$expiresIn,""" +
        (refresh?.let { """"refresh_token":"$it",""" } ?: "") + """"scope":"$scope"}"""

fun json(code: Int, body: String): MockResponse =
    MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

fun RecordedRequest.form(): Map<String, String> = body!!.utf8().split('&').filter { it.isNotEmpty() }.associate {
    val (k, v) = it.split('=', limit = 2)
    URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
}

fun MockWebServer.next(): RecordedRequest = takeRequest(5, TimeUnit.SECONDS) ?: error("no request")

const val READ_SCOPE = "openid read organization"
const val UPLOAD_SCOPE = "offline_access upload organization"

/**
 * A software EC key standing in for the Keystore device key; signs for real (JOSE r ‖ s). [exists] false
 * makes it behave like a phone before its first sign-in: [create] records the attestation challenge.
 */
class SoftDeviceKey(private var exists: Boolean = true) : DeviceKey {
    val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    var challenge: ByteArray? = null
    override fun exists() = exists
    override fun create(challenge: ByteArray) {
        if (exists) return
        this.challenge = challenge
        exists = true
    }
    override fun publicKeySpki(): ByteArray = pair.public.encoded
    override fun attestationChain(): List<ByteArray> = emptyList()
    override fun signEs256(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSAinP1363Format").run {
        initSign(pair.private)
        update(data)
        sign()
    }
}

/** One idp + one api server, an [AuthManager] over a [MemorySecretStore], and a fake clock. */
class AuthHarness : AutoCloseable {
    val idp = MockWebServer().apply { start() }
    val api = MockWebServer().apply { start() }
    val store = MemorySecretStore()
    var now = 1_000_000L
    val notices = mutableListOf<AuthState.SignInRequired>()
    val http: OkHttpClient = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
    val config = AuthConfig(issuer = idp.url("/auth/realms/fieldvoice"), apiBaseUrl = api.url("/api/v1/"))
    val endpoint = TokenEndpoint(http, config.endpoints, config.clientId)

    fun manager() = AuthManager(store, endpoint, clock = { now }, onSignInRequired = { notices += it })

    /** Signs both slots in for [sub] through code exchanges, consuming the idp requests. */
    fun signIn(m: AuthManager, sub: String = "user-1", readRt: String = "rt-read-0", uploadRt: String = "rt-up-0") {
        idp.enqueue(json(200, tokenJson(sub, READ_SCOPE, readRt)))
        check(m.completeSignIn(TokenSlot.READ, "code-r", "verifier-r", config.redirectUri) is SignInOutcome.Stored)
        idp.enqueue(json(200, tokenJson(sub, UPLOAD_SCOPE, uploadRt)))
        check(m.completeSignIn(TokenSlot.UPLOAD, "code-u", "verifier-u", config.redirectUri) is SignInOutcome.Stored)
        idp.next(); idp.next()
    }

    override fun close() {
        idp.close()
        api.close()
    }
}
