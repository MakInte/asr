package fieldvoice.sync.auth

import fieldvoice.core.security.Contact
import fieldvoice.core.security.ServerContact
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.UploadResult
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthManagerTest {
    private val h = AuthHarness()

    @After fun tearDown() = h.close()

    private val sid = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"

    @Test fun `sign-in stores one refresh token per slot and no access token`() {
        val m = h.manager()
        assertEquals(AuthState.SignedOut, m.state.value)
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-read-0")))
        assertEquals(SignInOutcome.Stored("user-1"), m.completeSignIn(TokenSlot.READ, "code-r", "ver-r", h.config.redirectUri))
        val exchange = h.idp.next()
        assertEquals("/auth/realms/fieldvoice/protocol/openid-connect/token", exchange.url.encodedPath)
        assertEquals(
            mapOf("client_id" to "fieldvoice-android", "grant_type" to "authorization_code", "code" to "code-r",
                "code_verifier" to "ver-r", "redirect_uri" to "fieldvoice://oauth2redirect"),
            exchange.form(),
        )
        // One slot is not a complete sign-in.
        assertEquals(AuthState.SignInRequired(TokenSlot.UPLOAD, "user-1", "no stored credential"), m.state.value)

        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-0")))
        assertIs<SignInOutcome.Stored>(m.completeSignIn(TokenSlot.UPLOAD, "code-u", "ver-u", h.config.redirectUri))
        assertEquals(AuthState.SignedIn("user-1"), m.state.value)
        assertEquals(setOf("auth.read", "auth.upload"), h.store.names())
        assertTrue("rt-read-0" in h.store.get("auth.read")!! && "rt-up-0" in h.store.get("auth.upload")!!)
        assertFalse(h.store.names().any { "eyJ" in h.store.get(it)!! }, "access tokens stay in RAM")
        // A new manager (process restart) sees the stored grants.
        assertEquals(AuthState.SignedIn("user-1"), h.manager().state.value)
    }

    @Test fun `an upload grant that can read, or a grant for another user, is refused and not stored`() {
        val m = h.manager()
        h.idp.enqueue(json(200, tokenJson("user-1", "upload read organization", "rt")))
        val wide = m.completeSignIn(TokenSlot.UPLOAD, "c", "v", h.config.redirectUri)
        assertIs<SignInOutcome.Failed>(wide)
        assertTrue("must not carry scope [read]" in wide.reason, wide.reason)
        h.idp.enqueue(json(200, tokenJson("user-1", "openid organization", "rt")))
        assertIs<SignInOutcome.Failed>(m.completeSignIn(TokenSlot.READ, "c", "v", h.config.redirectUri))
        assertTrue(h.store.names().isEmpty())

        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-r")))
        assertIs<SignInOutcome.Stored>(m.completeSignIn(TokenSlot.READ, "c", "v", h.config.redirectUri))
        h.idp.enqueue(json(200, tokenJson("user-2", UPLOAD_SCOPE, "rt-u")))
        val other = m.completeSignIn(TokenSlot.UPLOAD, "c", "v", h.config.redirectUri)
        assertIs<SignInOutcome.Failed>(other)
        assertEquals(setOf("auth.read"), h.store.names())
    }

    @Test fun `access tokens are cached until near expiry, then refreshed with the slot's own scope and rotated`() {
        val m = h.manager()
        h.signIn(m)
        val first = m.accessToken(TokenSlot.UPLOAD)!!
        assertEquals(first, m.accessToken(TokenSlot.UPLOAD))
        assertEquals(0, h.idp.requestCount - 2, "no refresh while the token is fresh")

        h.now += 541_000 // 600 s token, 60 s skew
        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-1", n = 1)))
        val second = m.accessToken(TokenSlot.UPLOAD)!!
        assertTrue(second != first)
        val refresh = h.idp.next().form()
        assertEquals(mapOf("client_id" to "fieldvoice-android", "grant_type" to "refresh_token", "refresh_token" to "rt-up-0",
            "scope" to "upload organization offline_access"), refresh)
        assertTrue("rt-up-1" in h.store.get("auth.upload")!!, "rotated refresh token stored")

        h.now += 541_000
        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-2", n = 2)))
        m.accessToken(TokenSlot.UPLOAD)
        assertEquals("rt-up-1", h.idp.next().form()["refresh_token"], "the old refresh token is never sent again")
        assertTrue(h.store.get("auth.read")!!.contains("rt-read-0"), "the read slot is untouched")
    }

    @Test fun `a refused refresh clears only that slot and asks once to sign in again`() {
        val m = h.manager()
        h.signIn(m)
        h.now += 700_000
        h.idp.enqueue(json(400, """{"error":"invalid_grant","error_description":"Session not active"}"""))
        assertNull(m.accessToken(TokenSlot.READ))
        assertEquals(AuthState.SignInRequired(TokenSlot.READ, "user-1", "refresh refused: invalid_grant"), m.state.value)
        assertEquals(listOf(TokenSlot.READ), h.notices.map { it.slot })
        assertEquals(setOf("auth.upload"), h.store.names())
        assertNull(m.accessToken(TokenSlot.READ), "no request without a grant")
        assertEquals(1, h.notices.size)

        // Uploads keep working on their own grant (a lapsed read grant must not strand the queue).
        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-1")))
        assertTrue(m.accessToken(TokenSlot.UPLOAD) != null)
    }

    @Test fun `token endpoint outages keep the grant and surface as retryable network failures`() {
        val m = h.manager()
        h.signIn(m)
        h.now += 700_000
        h.idp.enqueue(json(503, "{}"))
        assertFailsWith<IOException> { m.accessToken(TokenSlot.UPLOAD) }
        assertEquals(AuthState.SignedIn("user-1"), m.state.value)
        assertEquals(setOf("auth.read", "auth.upload"), h.store.names())

        h.idp.enqueue(json(503, "{}"))
        val clients = ApiClients(h.config, h.http, m)
        val r = clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1)
        assertIs<ApiFailure.Network>(r)
        assertTrue(r.retryable)
        assertEquals(0, h.api.requestCount, "nothing sent without a token")
    }

    @Test fun `a 401 refreshes once and retries with the new token`() {
        val m = h.manager()
        h.signIn(m)
        val clients = ApiClients(h.config, h.http, m)
        val stale = m.accessToken(TokenSlot.UPLOAD)!!
        h.api.enqueue(json(401, ""))
        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-1", n = 1)))
        h.api.enqueue(json(201, """{"status":"stored","seq":1,"sha256":"00"}"""))

        val r = clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1)
        assertIs<UploadResult.Stored<*>>(r)
        assertEquals("Bearer $stale", h.api.next().headers["Authorization"])
        val retried = h.api.next().headers["Authorization"]!!
        assertTrue(retried != "Bearer $stale" && retried.startsWith("Bearer "))
        assertEquals("refresh_token", h.idp.next().form()["grant_type"])
        assertEquals(AuthState.SignedIn("user-1"), m.state.value)
    }

    @Test fun `401 after a refresh is AuthRequired, posts the notice, and keeps the work and the grant`() {
        val m = h.manager()
        h.signIn(m)
        val clients = ApiClients(h.config, h.http, m)
        m.accessToken(TokenSlot.READ)
        h.api.enqueue(json(401, """{"type":"t","title":"unauthenticated","status":401,"code":"unauthenticated"}"""))
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-read-1", n = 1)))
        h.api.enqueue(json(401, """{"type":"t","title":"unauthenticated","status":401,"code":"unauthenticated"}"""))

        val r = clients.read.getSession(sid)
        assertIs<ApiFailure.AuthRequired>(r)
        assertFalse(r.retryable)
        assertEquals("unauthenticated", r.problem?.code)
        assertEquals(2, h.api.requestCount, "exactly one retry")
        assertEquals(TokenSlot.READ, (m.state.value as AuthState.SignInRequired).slot)
        assertEquals(1, h.notices.size)
        assertTrue("rt-read-1" in h.store.get("auth.read")!!, "grant kept: the refusal may be the server's")

        // The next good answer clears the notice.
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-read-2", n = 2)))
        assertTrue(m.accessToken(TokenSlot.READ) != null)
        assertEquals(AuthState.SignedIn("user-1"), m.state.value)
    }

    @Test fun `concurrent 401s on one slot share a single refresh`() {
        val m = h.manager()
        h.signIn(m)
        val stale = m.accessToken(TokenSlot.UPLOAD)!!
        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-up-1", n = 1)))
        val pool = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        val results = (1..8).map { pool.submit<String?> { go.await(); m.onUnauthorized(TokenSlot.UPLOAD, stale) } }
        go.countDown()
        val fresh = results.map { it.get(5, TimeUnit.SECONDS) }.toSet()
        pool.shutdown()
        assertEquals(1, fresh.size)
        assertTrue(fresh.single() != stale)
        assertEquals(3, h.idp.requestCount, "two code exchanges + one refresh")
    }

    @Test fun `the upload client only ever presents the upload slot`() {
        val m = h.manager()
        h.signIn(m)
        val clients = ApiClients(h.config, h.http, m)
        h.api.enqueue(json(201, """{"status":"stored","seq":1,"sha256":"00"}"""))
        clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1)
        val presented = h.api.next().headers["Authorization"]!!.removePrefix("Bearer ")
        assertEquals("offline_access upload organization", Jwt.claims(presented)!!["scope"].toString().trim('"'))
        assertEquals(m.accessToken(TokenSlot.UPLOAD), presented)
    }

    @Test fun `sign-out revokes both refresh tokens and forgets them`() {
        val m = h.manager()
        h.signIn(m)
        h.idp.enqueue(MockResponse.Builder().code(200).build())
        h.idp.enqueue(MockResponse.Builder().code(200).build())
        m.signOut()
        val revoked = listOf(h.idp.next(), h.idp.next())
        assertTrue(revoked.all { it.url.encodedPath.endsWith("/protocol/openid-connect/revoke") })
        assertEquals(setOf("rt-read-0", "rt-up-0"), revoked.map { it.form()["token"] }.toSet())
        assertTrue(h.store.names().isEmpty())
        assertEquals(AuthState.SignedOut, m.state.value)
        assertNull(m.accessToken(TokenSlot.UPLOAD))
    }

    @Test fun `an unreadable store counts as signed out`() {
        h.signIn(h.manager())
        h.store.failReads = true
        val m = h.manager()
        assertEquals(AuthState.SignedOut, m.state.value)
        assertNull(m.accessToken(TokenSlot.READ))
        val read = ApiClients(h.config, h.http, m).read.getSession(sid)
        assertEquals(ApiFailure.NoCredential, read)
        assertIs<ApiResult<*>>(read)
    }

    private class Contacts : ServerContact {
        val seen = mutableListOf<Long>()
        override fun last() = seen.lastOrNull()?.let { Contact(it) }
        override fun record(serverUtcMs: Long?, localUtcMs: Long) { seen += serverUtcMs ?: localUtcMs }
    }

    @Test fun `only accepted authenticated calls count as server contact (T5_6)`() {
        val m = h.manager()
        h.signIn(m)
        val contact = Contacts()
        val clients = ApiClients(h.config, h.http, m, contact, nowUtcMs = { h.now })

        // Unauthenticated: the attestation challenge proves nothing about this device.
        h.api.enqueue(json(200, """{"challenge":"AAAA","expires_at":"2026-12-14T00:00:00Z"}"""))
        clients.read.attestationChallenge()
        // Refused: an error from the server isn't acceptance.
        h.api.enqueue(json(403, """{"type":"t","title":"forbidden","status":403,"code":"device_revoked"}"""))
        clients.read.getSession(sid)
        h.api.enqueue(json(500, "{}"))
        clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1)
        assertEquals(emptyList(), contact.seen)

        // Accepted with the upload slot's token, then the read slot's.
        h.now += 10_000L
        h.api.enqueue(json(201, """{"status":"stored","seq":1,"sha256":"00"}"""))
        assertIs<UploadResult.Stored<*>>(clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1))
        val acceptedAt = h.now; h.now += 10_000L
        h.api.enqueue(json(404, "{}"))
        clients.read.getSession(sid)
        assertEquals(listOf(acceptedAt), contact.seen)

        // With a Date header the server's clock wins over the phone's.
        h.api.enqueue(json(201, """{"status":"stored","seq":1,"sha256":"00"}""").newBuilder().setHeader("Date", "Fri, 15 Jan 2027 08:00:00 GMT").build())
        assertIs<UploadResult.Stored<*>>(clients.upload.putChunk(sid, 1, byteArrayOf(1), 0, 1))
        assertEquals(listOf(acceptedAt, 1_800_000_000_000L), contact.seen)
        assertTrue(h.now != 1_800_000_000_000L)
    }

    @Test fun `no contact log, no interceptor`() {
        val m = h.manager()
        h.signIn(m)
        h.api.enqueue(json(201, """{"status":"stored","seq":1,"sha256":"00"}"""))
        assertIs<UploadResult.Stored<*>>(ApiClients(h.config, h.http, m).upload.putChunk(sid, 1, byteArrayOf(1), 0, 1))
    }
}
