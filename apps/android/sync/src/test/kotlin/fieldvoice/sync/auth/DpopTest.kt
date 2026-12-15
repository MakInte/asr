package fieldvoice.sync.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mockwebserver3.MockResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

class DpopTest {
    private val key = SoftDeviceKey()
    private var now = 1_700_000_000_123L
    private var n = 0
    private val signTimes = mutableListOf<Long>()
    private val signer = DpopSigner(key, clock = { now }, jti = { "jti-${n++}" }, onSigned = { signTimes += it })

    private class Proof(val header: JsonObject, val claims: JsonObject, val input: String, val signature: ByteArray)

    private fun parse(proof: String): Proof {
        val parts = proof.split('.')
        assertEquals(3, parts.size)
        fun obj(s: String) = Json.parseToJsonElement(Base64.getUrlDecoder().decode(s).decodeToString()).jsonObject
        return Proof(obj(parts[0]), obj(parts[1]), parts[0] + "." + parts[1], Base64.getUrlDecoder().decode(parts[2]))
    }

    private fun verifies(p: Proof) = Signature.getInstance("SHA256withECDSAinP1363Format").run {
        initVerify(key.pair.public)
        update(p.input.encodeToByteArray())
        verify(p.signature)
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.encodeToByteArray())
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    // ---- the proof ---------------------------------------------------------------------------------

    @Test fun `a proof carries the RFC 9449 header and claims and verifies with the device key`() {
        val p = parse(signer.proof("post", "https://idp.example/auth/realms/fv/protocol/openid-connect/token?x=1#f".toHttpUrl()))
        assertEquals("dpop+jwt", p.header.str("typ"))
        assertEquals("ES256", p.header.str("alg"))
        assertEquals(signer.jwk, p.header["jwk"])
        assertEquals(setOf("kty", "crv", "x", "y"), p.header["jwk"]!!.jsonObject.keys) // public members only
        assertEquals("POST", p.claims.str("htm"))
        assertEquals("https://idp.example/auth/realms/fv/protocol/openid-connect/token", p.claims.str("htu"))
        assertEquals(now / 1000, p.claims["iat"]!!.jsonPrimitive.long)
        assertEquals("jti-0", p.claims.str("jti"))
        assertNull(p.claims["nonce"])
        assertNull(p.claims["ath"])
        assertEquals(64, p.signature.size)
        assertTrue(verifies(p))
        assertEquals(1, signTimes.size)
    }

    @Test fun `every proof has a fresh jti, and nonce and ath appear when given`() {
        val url = "https://api.example/api/v1/sessions".toHttpUrl()
        val a = parse(signer.proof("GET", url, nonce = "n-1", accessToken = "at.x.y"))
        val b = parse(signer.proof("GET", url))
        assertFalse(a.claims.str("jti") == b.claims.str("jti"))
        assertEquals("n-1", a.claims.str("nonce"))
        assertEquals(b64(sha256("at.x.y")), a.claims.str("ath"))
        assertTrue(verifies(a) && verifies(b))
    }

    @Test fun `the thumbprint is RFC 7638 over the required members in order`() {
        val j = signer.jwk
        val expected = """{"crv":"P-256","kty":"EC","x":"${j.str("x")}","y":"${j.str("y")}"}"""
        assertEquals(b64(sha256(expected)), signer.thumbprint)
        // Coordinates are always 32 bytes, even when the top byte is zero.
        assertEquals(32, Base64.getUrlDecoder().decode(j.str("x")).size)
        assertEquals(32, Base64.getUrlDecoder().decode(j.str("y")).size)
    }

    // ---- the token endpoint ------------------------------------------------------------------------

    private val h = AuthHarness()
    private val endpoint = TokenEndpoint(h.http, h.config.endpoints, h.config.clientId, SenderConstraint.Dpop(signer))

    @After fun tearDown() = h.close()

    private fun nonceError(nonce: String) = MockResponse.Builder().code(400)
        .body("""{"error":"use_dpop_nonce","error_description":"Authorization server requires nonce in DPoP proof"}""")
        .addHeader("Content-Type", "application/json").addHeader("DPoP-Nonce", nonce).build()

    @Test fun `code exchange, refresh and revocation each carry a proof for their own URL`() {
        h.idp.enqueue(json(200, tokenJson("u", READ_SCOPE, "rt-1")))
        h.idp.enqueue(json(200, tokenJson("u", READ_SCOPE, "rt-2")))
        h.idp.enqueue(json(200, ""))
        assertTrue(endpoint.exchangeCode("c", "v", h.config.redirectUri) is TokenResult.Granted)
        assertTrue(endpoint.refresh("rt-1", READ_SCOPE) is TokenResult.Granted)
        assertTrue(endpoint.revoke("rt-2"))
        val urls = listOf(h.config.endpoints.token, h.config.endpoints.token, h.config.endpoints.revocation)
        for (url in urls) {
            val r = h.idp.next()
            val p = parse(r.headers["DPoP"] ?: error("no DPoP header on ${r.url}"))
            assertEquals("POST", p.claims.str("htm"))
            assertEquals(DpopSigner.htu(url), p.claims.str("htu"))
            assertTrue(verifies(p))
        }
    }

    @Test fun `use_dpop_nonce is retried once with the server's nonce, which later proofs reuse`() {
        h.idp.enqueue(nonceError("nonce-A"))
        h.idp.enqueue(json(200, tokenJson("u", READ_SCOPE, "rt-1")))
        assertTrue(endpoint.exchangeCode("c", "v", h.config.redirectUri) is TokenResult.Granted)
        assertNull(parse(h.idp.next().headers["DPoP"]!!).claims["nonce"])
        val retry = parse(h.idp.next().headers["DPoP"]!!)
        assertEquals("nonce-A", retry.claims.str("nonce"))
        assertEquals("jti-1", retry.claims.str("jti")) // a new proof, not a replay

        h.idp.enqueue(json(200, tokenJson("u", READ_SCOPE, "rt-2")))
        assertTrue(endpoint.refresh("rt-1", READ_SCOPE) is TokenResult.Granted)
        assertEquals("nonce-A", parse(h.idp.next().headers["DPoP"]!!).claims.str("nonce"))
    }

    @Test fun `a nonce sent with a success replaces the old one`() {
        h.idp.enqueue(json(200, tokenJson("u", READ_SCOPE, "rt-1")).newBuilder().addHeader("DPoP-Nonce", "nonce-B").build())
        h.idp.enqueue(json(200, tokenJson("u", READ_SCOPE, "rt-2")))
        endpoint.exchangeCode("c", "v", h.config.redirectUri)
        endpoint.refresh("rt-1", READ_SCOPE)
        h.idp.next()
        assertEquals("nonce-B", parse(h.idp.next().headers["DPoP"]!!).claims.str("nonce"))
    }

    @Test fun `a second use_dpop_nonce in a row is a rejection, not a loop`() {
        h.idp.enqueue(nonceError("nonce-A"))
        h.idp.enqueue(nonceError("nonce-B"))
        val r = endpoint.refresh("rt-1", READ_SCOPE)
        assertEquals("use_dpop_nonce", (r as TokenResult.Rejected).error)
        assertEquals(2, h.idp.requestCount)
    }

    @Test fun `use_dpop_nonce without a nonce header is not retried`() {
        h.idp.enqueue(json(400, """{"error":"use_dpop_nonce"}"""))
        assertTrue(endpoint.refresh("rt-1", READ_SCOPE) is TokenResult.Rejected)
        assertEquals(1, h.idp.requestCount)
    }

    @Test fun `bearer sends no DPoP header`() {
        h.idp.enqueue(json(200, tokenJson("u", READ_SCOPE, "rt-1")))
        h.endpoint.refresh("rt-0", READ_SCOPE)
        assertNull(h.idp.next().headers["DPoP"])
    }
}
