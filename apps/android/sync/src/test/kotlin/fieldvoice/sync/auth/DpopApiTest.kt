package fieldvoice.sync.auth

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.UploadResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** DPoP on API calls (plan 13 T5.2; RFC 9449 §7, §8): `Authorization: DPoP`, `ath`, and the API's nonce. */
class DpopApiTest {
    private val h = AuthHarness()
    private val signer = DpopSigner(SoftDeviceKey(), clock = { h.now })
    private val dpop = SenderConstraint.Dpop(signer)
    // No constraint passed: AuthManager takes the endpoint's, so API calls can't silently stay Bearer.
    private val m = AuthManager(h.store, TokenEndpoint(h.http, h.config.endpoints, h.config.clientId, dpop),
        clock = { h.now }, onSignInRequired = { h.notices += it })
    private val clients = ApiClients(h.config, h.http, m)
    private val sid = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
    private val stored = """{"status":"stored","seq":1,"sha256":"00"}"""

    @After fun tearDown() = h.close()

    private fun claims(r: RecordedRequest): JsonObject {
        val proof = r.headers["DPoP"] ?: error("no DPoP header on ${r.url}")
        return Json.parseToJsonElement(Base64.getUrlDecoder().decode(proof.split('.')[1]).decodeToString()).jsonObject
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    private fun ath(token: String) = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(token.encodeToByteArray()))

    private fun nonceChallenge(nonce: String) = MockResponse.Builder().code(401)
        .addHeader("WWW-Authenticate", """DPoP algs="ES256", error="use_dpop_nonce", error_description="x"""")
        .addHeader("DPoP-Nonce", nonce)
        .addHeader("Content-Type", "application/problem+json")
        .body("""{"type":"t","title":"Unauthenticated","status":401,"code":"use_dpop_nonce"}""").build()

    private fun invalidToken() = MockResponse.Builder().code(401)
        .addHeader("WWW-Authenticate", """DPoP algs="ES256", error="invalid_token"""")
        .addHeader("Content-Type", "application/problem+json")
        .body("""{"type":"t","title":"Unauthenticated","status":401,"code":"invalid_token"}""").build()

    @Test fun `an API call sends the token with the DPoP scheme and a proof for this request`() {
        h.signIn(m)
        h.api.enqueue(json(201, stored))
        assertIs<UploadResult.Stored<*>>(clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1))
        val r = h.api.next()
        val token = m.accessToken(TokenSlot.UPLOAD)!!
        assertEquals("DPoP $token", r.headers["Authorization"])
        val c = claims(r)
        assertEquals("PUT", c.str("htm"))
        assertEquals(h.api.url("/api/v1/sessions/$sid/chunks/1").toString(), c.str("htu"))
        assertEquals(ath(token), c.str("ath"))
        assertNull(c["nonce"])
    }

    @Test fun `use_dpop_nonce is re-signed once with the nonce, without a refresh, and later calls reuse it`() {
        h.signIn(m)
        h.api.enqueue(nonceChallenge("n-1"))
        h.api.enqueue(json(201, stored))
        h.api.enqueue(json(201, stored).newBuilder().addHeader("DPoP-Nonce", "n-2").build())
        h.api.enqueue(json(201, stored))
        assertIs<UploadResult.Stored<*>>(clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1))
        val first = claims(h.api.next())
        val retry = claims(h.api.next())
        assertNull(first["nonce"])
        assertEquals("n-1", retry.str("nonce"))
        assertNotEquals(first.str("jti"), retry.str("jti"), "a new proof, not a replay")
        assertEquals(2, h.idp.requestCount, "the two sign-in exchanges only: no refresh for a nonce")

        clients.upload.putChunk(sid, 2, byteArrayOf(2), 0, 1)
        assertEquals("n-1", claims(h.api.next()).str("nonce"))
        // A nonce on a success replaces the old one, for both slots (one key, one API).
        clients.read.getSession(sid)
        assertEquals("n-2", claims(h.api.next()).str("nonce"))
        assertEquals(AuthState.SignedIn("user-1"), m.state.value)
    }

    @Test fun `a second nonce challenge in one call gives up without a refresh or a sign-in notice`() {
        h.signIn(m)
        h.api.enqueue(nonceChallenge("n-1"))
        h.api.enqueue(nonceChallenge("n-2"))
        val r = clients.read.getSession(sid)
        assertIs<ApiFailure.AuthRequired>(r)
        assertEquals("use_dpop_nonce", r.problem?.code)
        assertEquals(2, h.api.requestCount)
        assertEquals(2, h.idp.requestCount)
        assertTrue(h.notices.isEmpty())
    }

    @Test fun `a token refusal after a nonce retry still refreshes once, with a new ath`() {
        h.signIn(m)
        val stale = m.accessToken(TokenSlot.UPLOAD)!!
        h.api.enqueue(nonceChallenge("n-1"))
        h.api.enqueue(invalidToken())
        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-1", n = 1)))
        h.api.enqueue(json(201, stored))
        assertIs<UploadResult.Stored<*>>(clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1))
        h.api.next(); h.api.next()
        val last = h.api.next()
        val fresh = m.accessToken(TokenSlot.UPLOAD)!!
        assertNotEquals(stale, fresh)
        assertEquals("DPoP $fresh", last.headers["Authorization"])
        assertEquals(ath(fresh), claims(last).str("ath"))
        assertEquals("n-1", claims(last).str("nonce"))
        assertEquals("refresh_token", h.idp.next().form()["grant_type"]) // signIn() consumed the two exchanges
    }

    @Test fun `a 401 after the refresh is still AuthRequired with the notice`() {
        h.signIn(m)
        h.api.enqueue(invalidToken())
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-read-1", n = 1)))
        h.api.enqueue(invalidToken())
        assertIs<ApiFailure.AuthRequired>(clients.read.getSession(sid))
        assertEquals(2, h.api.requestCount)
        assertEquals(TokenSlot.READ, (m.state.value as AuthState.SignInRequired).slot)
    }

    @Test fun `a redirect from the API is an error, and the token and proof never go to the new location`() {
        h.signIn(m)
        val elsewhere = mockwebserver3.MockWebServer().apply { start() }
        try {
            h.api.enqueue(MockResponse.Builder().code(307).addHeader("Location", elsewhere.url("/api/v1/sessions/$sid/chunks/1")).build())
            val result = clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1)
            assertEquals(307, assertIs<ApiFailure.Http>(result).status)
            assertTrue(!result.retryable)
            assertEquals(0, elsewhere.requestCount)
            assertEquals(1, h.api.requestCount)
        } finally {
            elsewhere.close()
        }
    }
}
