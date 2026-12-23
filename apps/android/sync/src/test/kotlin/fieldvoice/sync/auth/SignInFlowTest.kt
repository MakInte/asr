package fieldvoice.sync.auth

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ReceiptKey
import fieldvoice.sync.trust.OrgKeyFixture
import fieldvoice.sync.api.UploadKey
import fieldvoice.sync.trust.ReceiptKeyPins
import fieldvoice.sync.trust.UploadKeyPins
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SignInFlowTest {
    private val h = AuthHarness()
    private val key = SoftDeviceKey()
    private val m = h.manager()
    private val enrolment = DeviceEnrolment(h.store, ApiClients(h.config, h.http, m).read, key, DeviceInfo("Google", "Pixel 7a", 36, "0.1.0"))
    private val flow = SignInFlow(m, enrolment)

    @After fun tearDown() = h.close()

    private fun code(n: String) = BrowserResult.Code("code-$n", "verifier-$n", h.config.redirectUri)

    private fun deviceOk(id: String = "dev-1", code: Int = 201) = h.api.enqueue(json(code, """{"device_id":"$id","enrolled_at":"2026-12-11T00:00:00Z"}"""))

    @Test fun `read interactively, upload silently, then register the device with the read slot`() {
        val first = flow.start()
        assertEquals(SignInFlow.Step.Browser(TokenSlot.READ, silent = false), first)
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-r")))
        val second = flow.onBrowserResult(first as SignInFlow.Step.Browser, code("r"))
        assertEquals(SignInFlow.Step.Browser(TokenSlot.UPLOAD, silent = true), second)

        h.idp.enqueue(json(200, tokenJson("user-1", UPLOAD_SCOPE, "rt-u")))
        deviceOk()
        val done = flow.onBrowserResult(second as SignInFlow.Step.Browser, code("u"))
        assertEquals(SignInFlow.Step.Done("user-1", "dev-1"), done)

        val reg = h.api.next()
        assertEquals("POST", reg.method)
        assertEquals("/api/v1/devices", reg.url.encodedPath)
        val presented = reg.headers["Authorization"]!!.removePrefix("Bearer ")
        assertEquals(READ_SCOPE, Jwt.claims(presented)!!["scope"]!!.jsonPrimitive.content, "enrolment uses the read slot")
        val body = FieldVoiceJson.parseToJsonElement(reg.body!!.utf8()).jsonObject
        val installId = body["install_id"]!!.jsonPrimitive.content
        assertEquals(installId, reg.headers["Idempotency-Key"])
        assertEquals("android", body["platform"]!!.jsonPrimitive.content)
        assertTrue(Base64.getDecoder().decode(body["public_key_spki"]!!.jsonPrimitive.content).contentEquals(key.publicKeySpki()))
        assertEquals("dev-1", enrolment.deviceId())
        assertEquals("user-1", enrolment.enrolledSubject())

        // Already complete: nothing more to do, no request.
        assertEquals(SignInFlow.Step.Done("user-1", "dev-1"), flow.start())
        assertEquals(1, h.api.requestCount)
    }

    @Test fun `a silent step that needs the user falls back to an interactive one`() {
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-r")))
        val silent = flow.onBrowserResult(SignInFlow.Step.Browser(TokenSlot.READ, false), code("r")) as SignInFlow.Step.Browser
        assertEquals(SignInFlow.Step.Browser(TokenSlot.UPLOAD, silent = false),
            flow.onBrowserResult(silent, BrowserResult.Error("login_required")))
        assertIs<SignInFlow.Step.Failed>(flow.onBrowserResult(SignInFlow.Step.Browser(TokenSlot.UPLOAD, false), BrowserResult.Error("access_denied")))
        assertEquals(SignInFlow.Step.Failed("Sign-in was cancelled.", canRetry = true),
            flow.onBrowserResult(SignInFlow.Step.Browser(TokenSlot.UPLOAD, false), BrowserResult.Cancelled))
    }

    @Test fun `sign in again runs only the slot that needs it, and the install id stays the same`() {
        h.signIn(m)
        deviceOk()
        assertIs<SignInFlow.Step.Done>(flow.start())
        val installId = enrolment.installId()

        h.now += 700_000
        h.idp.enqueue(json(400, """{"error":"invalid_grant"}"""))
        m.accessToken(TokenSlot.READ)
        val again = flow.start()
        assertEquals(SignInFlow.Step.Browser(TokenSlot.READ, silent = false), again)
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-r2")))
        assertEquals(SignInFlow.Step.Done("user-1", "dev-1"), flow.onBrowserResult(again as SignInFlow.Step.Browser, code("r2")))
        assertTrue("rt-up-0" in h.store.get("auth.upload")!!, "the upload grant was never replaced")
        assertEquals(installId, enrolment.installId())
    }

    @Test fun `the passkey step registers on the browser session and replaces only the read grant (T6_8)`() {
        h.signIn(m)
        deviceOk()
        assertIs<SignInFlow.Step.Done>(flow.start())
        val upload = h.store.get("auth.upload")

        val step = flow.passkeySetup()
        assertEquals(SignInFlow.Step.Browser(TokenSlot.READ, silent = false, action = "webauthn-register-passwordless"), step)
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-pk")))
        assertEquals(SignInFlow.Step.PasskeyDone(registered = true),
            flow.onBrowserResult(step, code("pk").copy(actionStatus = "success")))
        assertTrue("rt-pk" in h.store.get("auth.read")!!)
        assertEquals(upload, h.store.get("auth.upload"), "the upload grant is untouched")
        assertEquals(1, h.api.requestCount, "no second registration")
    }

    @Test fun `a passkey step the person cancels or Keycloak refuses is not a registration (T6_8)`() {
        h.signIn(m)
        val step = flow.passkeySetup()
        assertEquals(SignInFlow.Step.PasskeyDone(registered = false), flow.onBrowserResult(step, BrowserResult.Cancelled))
        // Cancelled on Keycloak's page: it still signs the person in and says so.
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-c")))
        assertEquals(SignInFlow.Step.PasskeyDone(registered = false),
            flow.onBrowserResult(step, code("c").copy(actionStatus = "cancelled")))
        assertIs<SignInFlow.Step.Failed>(flow.onBrowserResult(step, BrowserResult.Error("invalid_request")))
        // Keycloak's page couldn't make one (no passkey manager on the phone): signed in, and marked failed (T8.8).
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-e")))
        assertEquals(SignInFlow.Step.PasskeyDone(registered = false, failed = true),
            flow.onBrowserResult(step, code("e").copy(actionStatus = "error")))
        h.idp.enqueue(json(200, tokenJson("user-1", READ_SCOPE, "rt-c")))
        flow.onBrowserResult(step, code("c2").copy(actionStatus = "cancelled"))
        // Another person in the browser can't take over the read slot.
        h.idp.enqueue(json(200, tokenJson("user-2", READ_SCOPE, "rt-x")))
        assertIs<SignInFlow.Step.Failed>(flow.onBrowserResult(step, code("x").copy(actionStatus = "success")))
        assertTrue("rt-c" in h.store.get("auth.read")!!)
    }

    @Test fun `a device owned by another user is refused with a message for a person`() {
        h.signIn(m)
        h.api.enqueue(json(403, """{"type":"t","title":"forbidden","status":403,"code":"device_not_owned"}"""))
        val r = flow.start()
        assertIs<SignInFlow.Step.Failed>(r)
        assertEquals(false, r.canRetry)
        assertTrue("another user" in r.message)
        h.api.enqueue(json(503, "{}"))
        assertEquals(true, (flow.start() as SignInFlow.Step.Failed).canRetry)
    }

    @Test fun `a phone without a device key makes it with the server's challenge before the browser opens`() {
        val fresh = SoftDeviceKey(exists = false)
        val flow = SignInFlow(m, DeviceEnrolment(h.store, ApiClients(h.config, h.http, m).read, fresh, DeviceInfo("Google", "Pixel 7a", 36, "0.1.0")))
        val challenge = ByteArray(41) { (it * 7).toByte() }
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(challenge)
        h.api.enqueue(json(200, """{"challenge":"$b64","expires_in":86400}"""))

        assertEquals(SignInFlow.Step.Browser(TokenSlot.READ, silent = false), flow.start())
        val get = h.api.next()
        assertEquals("GET", get.method)
        assertEquals("/api/v1/devices/attestation-challenge", get.url.encodedPath)
        assertEquals(null, get.headers["Authorization"], "fetched before there is any token")
        assertTrue(challenge.contentEquals(fresh.challenge), "the key is made with the server's bytes")

        // Made once: the next start doesn't ask again.
        flow.start()
        assertEquals(1, h.api.requestCount)
    }

    @Test fun `no challenge means no sign-in yet, and a retry`() {
        val fresh = SoftDeviceKey(exists = false)
        val flow = SignInFlow(m, DeviceEnrolment(h.store, ApiClients(h.config, h.http, m).read, fresh, DeviceInfo("Google", "Pixel 7a", 36, "0.1.0")))
        h.api.enqueue(json(503, """{"type":"t","title":"unavailable","status":503,"code":"dependency_unavailable"}"""))
        val r = flow.start()
        assertIs<SignInFlow.Step.Failed>(r)
        assertTrue(r.canRetry)
        assertEquals(false, fresh.exists(), "no key made without a challenge")
        h.api.enqueue(json(200, """{"challenge":"not base64!","expires_in":1}"""))
        assertEquals(true, (flow.start() as SignInFlow.Step.Failed).canRetry)
        assertEquals(false, fresh.exists())
    }

    @Test fun `a failed attestation is refused with the reason and the install id for the admin`() {
        h.signIn(m)
        h.api.enqueue(json(403, """{"type":"t","title":"forbidden","status":403,"code":"attestation_failed",""" +
            """"detail":"key attestation failed (software): … fieldvoice-admin allow-unattested …","reason":"software",""" +
            """"install_id":"${enrolment.installId()}"}"""))
        val r = flow.start()
        assertIs<SignInFlow.Step.Failed>(r)
        assertEquals(false, r.canRetry)
        assertEquals("This phone didn't pass the security check (software). Ask your admin to allow install ${enrolment.installId()}.", r.message)
        assertEquals(null, enrolment.deviceId())
    }

    @Test fun `enrolment pins the org receipt key once and a later enrolment can't swap it`() {
        val pins = ReceiptKeyPins(h.store)
        val org = OrgKeyFixture()
        fun withKey(k: OrgKeyFixture) = h.api.enqueue(json(200, """{"device_id":"dev-1","receipt_key":${FieldVoiceJson.encodeToString(ReceiptKey.serializer(), k.receiptKey)}}"""))
        h.signIn(m)
        withKey(org)
        assertIs<SignInFlow.Step.Done>(flow.start())
        assertEquals(listOf(org.kid), pins.pinned().map { it.kid })

        withKey(OrgKeyFixture())
        assertIs<EnrolResult.Enrolled>(enrolment.enrol("user-1"))
        assertEquals(listOf(org.kid), pins.pinned().map { it.kid }, "a different key needs an endorsement")

        enrolment.forget()
        assertEquals(emptyList(), pins.pinned())
    }

    @Test fun `enrolment pins the signed upload key and forget clears it (T5_7)`() {
        val pins = ReceiptKeyPins(h.store)
        val uploads = UploadKeyPins(h.store, pins)
        val org = OrgKeyFixture()
        val up = org.uploadKey()
        fun answer(upload: String) = h.api.enqueue(json(200, """{"device_id":"dev-1","receipt_key":${FieldVoiceJson.encodeToString(ReceiptKey.serializer(), org.receiptKey)}$upload}"""))
        h.signIn(m)
        answer("")
        assertIs<SignInFlow.Step.Done>(flow.start())
        assertEquals(null, uploads.current(), "no upload key yet: baseline")

        answer(""","upload_key":${FieldVoiceJson.encodeToString(UploadKey.serializer(), up)}""")
        assertIs<EnrolResult.Enrolled>(enrolment.enrol("user-1"))
        assertEquals(up.kid, uploads.current()?.kid)

        answer(""","upload_key":${FieldVoiceJson.encodeToString(UploadKey.serializer(), OrgKeyFixture().uploadKey())}""")
        assertIs<EnrolResult.Enrolled>(enrolment.enrol("user-1"))
        assertEquals(up.kid, uploads.current()?.kid, "an upload key the pinned org key didn't sign is ignored")

        enrolment.forget()
        assertEquals(null, uploads.current())
    }
}
