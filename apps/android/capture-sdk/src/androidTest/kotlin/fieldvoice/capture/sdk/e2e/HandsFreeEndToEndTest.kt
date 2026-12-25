package fieldvoice.capture.sdk.e2e

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import fieldvoice.capture.sdk.CaptureIntents
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.CaptureSdkConfig
import fieldvoice.capture.sdk.CaptureService
import fieldvoice.capture.sdk.EnrolledIdentity
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.capture.sdk.kws.Listening
import fieldvoice.capture.sdk.replay.ClipSource
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.review.ReviewState
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.GateState
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.security.AndroidSecurity
import fieldvoice.security.KeyScope
import fieldvoice.security.KeystoreDeviceKey
import fieldvoice.storage.db.ChunkStatus
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.VoiceReviewState
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.auth.ApiClients
import fieldvoice.sync.auth.AuthConfig
import fieldvoice.sync.auth.AuthManager
import fieldvoice.sync.auth.DeviceEnrolment
import fieldvoice.sync.auth.DeviceInfo
import fieldvoice.sync.auth.DpopSigner
import fieldvoice.sync.auth.SenderConstraint
import fieldvoice.sync.auth.SignInFlow
import fieldvoice.sync.auth.TokenEndpoint
import fieldvoice.sync.trust.DeviceUploadTrust
import fieldvoice.sync.trust.ReceiptKeyPins
import fieldvoice.sync.trust.UploadKeyPins
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * T4.7: hands-free, end to end, against the dev stack's stub (deploy/, `FV_STUB_ROTATION=hazard-urgent`).
 *
 * The real capture service, spotter, VAD, chunk writer, Room, uploader, result fetch worker, voice review
 * (Android TTS) and revision outbox, signed in to the dev realm and talking to the API through
 * `adb reverse tcp:8088`. Only the microphone is a fixture ([LiveFixtureMic], real time) and the login
 * page is filled in over HTTP ([KeycloakLogin]). Nothing touches the screen:
 *
 * wake ("okay field voice") → "this is urgent" → ~35 s of report → "stop recording" → a chunk uploads
 * while it still records (urgent) → sealed, uploaded, finalized → the stub's `hazard-urgent` result is
 * fetched → the phone reads it back → the worker says "yes confirm" once the phone stops talking → the
 * outbox sends the confirm → the server's report is confirmed and the Session is `DONE` → retention
 * crypto-shreds it on the verified receipt (T5.5): data key, package and row, and a leftover copy is unreadable.
 *
 * Run with `tools/e2e/run.sh`: it brings the stack up, sets up `adb reverse`, and passes the dev
 * password (`fvDevPassword`). Without the password or the stack the test skips with the reason. It
 * configures `CaptureSdk` itself, so it must be the only test in its process (the script runs it alone).
 */
@RunWith(AndroidJUnit4::class)
class HandsFreeEndToEndTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val args = InstrumentationRegistry.getArguments()
    private val origin = args.getString("fvPublicUrl") ?: "http://localhost:8088"
    private val voice = args.getString("fvVoice") ?: "samantha"
    private val root = File(app.noBackupFilesDir, "t47")
    private val clips by lazy { ClipSource(File(root, "assets/replay/clips")) }
    private val events = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    private val timeline = CopyOnWriteArrayList<String>()
    private val t0 = System.nanoTime()
    private var mic: LiveFixtureMic? = null

    @Before fun setUp() {
        val password = args.getString("fvDevPassword")
        assumeTrue("no fvDevPassword: run tools/e2e/run.sh (it passes the dev realm's password)", !password.isNullOrEmpty())
        assumeTrue("no API at $origin: run tools/e2e/run.sh (deploy/up.sh + adb reverse tcp:8088)", reachable("$origin/healthz"))
        assumeTrue("CaptureSdk is already configured in this process: run this test alone", !CaptureSdk.isConfigured)
        unpackAssets()
        val models = File(app.noBackupFilesDir, "models")
        assumeTrue("models not in the test APK: run tools/fetch-models.sh, then rebuild", Listening.available(models))
        // A clean phone: no Sessions or reports from earlier runs (the keys and the install id stay).
        // The seal chain stays: the install id and key do, so sign-in gets the same device_id back, and the
        // server refuses a seal seq that device already used (seal_conflict).
        val sealChain = File(app.noBackupFilesDir, "fieldvoice/seal_chain.json")
        val chain = sealChain.takeIf { it.exists() }?.readBytes()
        File(app.noBackupFilesDir, "fieldvoice").deleteRecursively()
        chain?.let { sealChain.parentFile!!.mkdirs(); sealChain.writeBytes(it) }
        listOf("", "-wal", "-shm", "-journal").forEach { File(app.noBackupFilesDir, FieldVoiceDatabase.NAME + it).delete() }

        val identity = signIn(password!!)
        CaptureSdk.micForTests = { clock, sink -> LiveFixtureMic(clock, sink).also { mic = it } }
        CaptureSdk.configure(
            app,
            CaptureSdkConfig(
                tool = SessionManifest.Tool("fieldcrew", "e2e", "utility.v1"),
                consentNoticeVersion = "test-notice",
                enrolment = { identity },
                uploadClient = { clients.upload },
                uploadTrust = { DeviceUploadTrust(deviceKey, pins) },
                readClient = { clients.read },
                telemetry = recorder,
            ),
        )
        assertTrue("startup recovery", CaptureSdk.awaitRecovery(10_000))
    }

    @After fun tearDown() {
        if (CaptureSdk.isConfigured && CaptureSdk.shift.value.phase != UiPhase.OFF) {
            CaptureSdk.stopShift()
            waitFor(10_000) { CaptureSdk.shift.value.phase == UiPhase.OFF }
        }
        CaptureSdk.micForTests = null
        println("$TAG timeline:\n  " + timeline.joinToString("\n  "))
    }

    @Test fun wakeHazardUrgentUploadStubResultReadBackConfirmDone() {
        startShift()
        val m = checkNotNull(mic) { "the service did not open the fixture mic" }
        mark("shift listening")
        // T5.6: the content screens are locked for the whole run (no lock screen on the test emulator, or a
        // PIN not entered recently); the hands-free review below must work regardless.
        val gate = CaptureSdk.readGate.state()
        assertNotEquals("read gate must be closed for this run (unlock the emulator and wait 5 min, or remove its PIN)", GateState.Open, gate)
        mark("read gate closed: $gate")

        // The worker: wake, the urgent keyword, the report, the end phrase.
        m.say(quiet(1_500))
        m.say(clips.keyword("start.okay_field_voice", voice))
        waitFor(10_000, "a wake to start a report") { CaptureSdk.shift.value.phase == UiPhase.RECORDING }
        val sid = checkNotNull(CaptureSdk.shift.value.sessionId)
        mark("recording $sid")
        m.say(quiet(500))
        m.say(clips.keyword("urgent.this_is_urgent", voice))
        for (line in 1..TALK_LINES) {
            m.say(quiet(400))
            m.say(clips.talk(line, voice))
        }
        m.say(quiet(600))
        m.say(clips.keyword("end.stop_recording", voice))

        // While it records: the urgent hint, and a chunk on the server before the report ends (T3.6).
        var urgentSeen = false
        var uploadedWhileRecording = false
        waitFor(90_000, "the end phrase to end the report") {
            if (CaptureSdk.shift.value.urgent && !urgentSeen) { urgentSeen = true; mark("urgent hint") }
            if (!uploadedWhileRecording && CaptureSdk.shift.value.phase == UiPhase.RECORDING) {
                val row = runBlocking { repo.get(sid) }
                val up = runBlocking { repo.chunks(sid) }.count { it.status == ChunkStatus.UPLOADED }
                if (row?.status == SessionStatus.RECORDING && up > 0) { uploadedWhileRecording = true; mark("chunk uploaded while recording") }
            }
            CaptureSdk.shift.value.phase == UiPhase.LISTENING
        }
        mark("report ended")
        val session = runBlocking { repo.get(sid) }!!
        assertEquals(Trigger.WAKE_WORD, session.trigger)
        assertEquals(EndReason.END_PHRASE, session.endReason)
        assertTrue("the urgent keyword marked the report", session.urgentHint && urgentSeen)
        assertTrue("an urgent report's first chunk is sent while it still records", uploadedWhileRecording)

        // Upload, the stub's result, the read-back; then "yes confirm" once the phone has stopped talking.
        var report: ReportEntity? = null
        var answered = false
        var announced = false
        waitFor(240_000, "the report to be read back, confirmed and sent (Session DONE)") {
            val s = runBlocking { repo.get(sid) }
            report = runBlocking { reportOf(sid) }
            if (!announced && report?.reviewState == VoiceReviewState.ANNOUNCED) { announced = true; mark("read-back started (${s?.status})") }
            if (!answered && events.any { it.first == "review_prompt_done" && it.second["state"] == "AwaitingCommand" }) {
                answered = true
                mark("phone stopped talking; worker says \"yes confirm\"")
                m.say(quiet(300))
                m.say(clips.keyword("confirm.yes_confirm", voice))
            }
            s?.status == SessionStatus.DONE
        }
        mark("session DONE")
        assertNotEquals("nothing in the voice review opened the read gate", GateState.Open, CaptureSdk.readGate.state())

        val r = checkNotNull(report) { "no report for $sid" }
        assertEquals("utility.hazard@1.0.0", r.reportType)
        assertTrue(r.urgent)
        assertEquals(ReportStatus.CONFIRMED, r.status)
        assertTrue("the report was read back", announced)
        assertTrue("TTS failures: ${events.filter { it.first == "review_tts_failed" }}", events.none { it.first == "review_tts_failed" })
        val sent = runBlocking { repo.revisionsFor(r.reportId) }
        assertEquals(listOf(OutboxStatus.ACKED), sent.map { it.status })
        // The report offered escalation (critical, urgent): "yes confirm" there confirms and alerts dispatch.
        assertEquals("escalate", sent.single().kind)

        // The server's view.
        val server = clients.read.getSession(sid)
        assertTrue("GET /sessions: $server", server is ApiResult.Ok && server.value.urgent == true)
        val bundle = clients.read.getSessionResult(sid)
        assertTrue("GET /result: $bundle", bundle is ApiResult.Ok)
        val onServer = (bundle as ApiResult.Ok).value.reports.single()
        assertEquals(ReviewState.CONFIRMED, onServer.reviewState)
        assertEquals(r.reportId, onServer.id)

        // T5.18: the metrics' starting points, and the phone's measurements exported to the API (and on to the
        // dev stack's collector, which tools/e2e-hands-free.sh reads afterwards).
        val timed = runBlocking { repo.get(sid) }!!
        assertTrue("seal time and end of speech recorded", timed.sealedUtcMs != null && timed.speechEndUtcMs != null)
        waitFor(120_000, "the phone's metrics to be exported") {
            events.any { it.first == "metrics_export" && it.second["detail"].toString().startsWith("sent") } &&
                runBlocking { repo.metrics.count() } == 0
        }
        val latency = (System.currentTimeMillis() - timed.speechEndUtcMs!!) / 1000
        mark("metrics exported (end of speech was ${latency}s ago)")

        // T5.7: with the org's upload key pinned on API 35+, the Session key was sealed to K_read and to it.
        val rt0 = CaptureSdk.runtime()
        val enc = rt0.store.readManifest(SessionId(sid))!!.enc
        val upload = UploadKeyPins(secrets, pins).current()
        if (upload != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            assertEquals("manifest enc names the pinned upload key", upload.kid, enc?.kid)
            assertEquals(enc, rt0.security.keys.uploadWrap(KeyScope.session(sid)))
            mark("hardened: Session key sealed to K_read and upload key ${upload.kid.take(8)}")
        } else {
            assertEquals(null, enc)
            mark("baseline: no upload key pinned")
        }

        // T5.5: the verified receipt acked the Session; with the report settled, retention crypto-shreds it.
        val acked = runBlocking { repo.get(sid) }!!
        assertTrue("acked by a verified receipt", acked.ackedUtcMs != null && acked.receiptJws != null)
        val rt = CaptureSdk.runtime()
        val pkg = rt.store.dir(SessionId(sid)).root
        val remnant = File(root, "remnant-$sid").apply { deleteRecursively() }
        pkg.copyRecursively(remnant) // what flash may keep after a delete: the ciphertext
        assertTrue("the data key exists before retention", rt.security.keys.streamingKey(KeyScope.session(sid), create = false) != null)
        val shred = runBlocking { CaptureSdk.runRetention() }!!
        assertEquals(listOf(sid), shred.ackedShredded)
        assertEquals(SessionStatus.PURGED, runBlocking { repo.get(sid) }!!.status)
        assertTrue("package deleted", !pkg.exists())
        assertTrue("data key deleted", rt.security.keys.streamingKey(KeyScope.session(sid), create = false) == null)
        remnant.copyRecursively(pkg)
        val read = runCatching { rt.store.readOpen(SessionId(sid)) }
        pkg.deleteRecursively()
        remnant.deleteRecursively()
        assertTrue("the leftover ciphertext is unreadable: $read", read.exceptionOrNull() is java.io.IOException)
        mark("session crypto-shredded")
    }

    // ---- sign-in -----------------------------------------------------------------------------------

    private val config by lazy { AuthConfig.forDevStack(origin) }
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val secrets by lazy { AndroidSecurity.create(app).secrets }
    // Made by the sign-in flow with the server's attestation challenge (T5.3); the test APK is installed
    // fresh each run, so there is no key from an earlier one.
    private val deviceKey by lazy { KeystoreDeviceKey(app) }
    private val auth by lazy {
        // The realm requires DPoP-bound tokens for the phone client (T5.1).
        AuthManager(secrets, TokenEndpoint(http, config.endpoints, config.clientId, SenderConstraint.Dpop(DpopSigner(deviceKey))))
    }
    private val clients by lazy { ApiClients(config, http, auth) }
    // The org receipt key from enrolment (T5.4): the uploader accepts only receipts it signed.
    private val pins by lazy { ReceiptKeyPins(secrets) }
    private val enrolment: DeviceEnrolment by lazy {
        DeviceEnrolment(
            store = secrets, read = clients.read,
            deviceKey = deviceKey, pins = pins,
            info = DeviceInfo(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, "e2e"),
        )
    }

    /** The app's sign-in sequence, with [KeycloakLogin] in place of the Custom Tab. */
    private fun signIn(password: String): EnrolledIdentity {
        auth.signOut(revoke = false)
        enrolment.forget()
        val login = KeycloakLogin(config, args.getString("fvUser") ?: "worker", password)
        val flow = SignInFlow(auth, enrolment)
        var step = flow.start()
        repeat(4) {
            val b = step as? SignInFlow.Step.Browser ?: return@repeat
            step = flow.onBrowserResult(b, login.authorize(b.slot.scope, b.silent))
        }
        val done = step as? SignInFlow.Step.Done ?: error("sign-in ended in $step")
        mark("signed in, device ${done.deviceId}")
        return EnrolledIdentity(userId = done.subject, deviceId = done.deviceId)
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private val repo get() = CaptureSdk.runtime().uploads.repo

    private suspend fun reportOf(sid: String): ReportEntity? =
        repo.observeQueueWithReports().first().reports.firstOrNull { it.sessionId == sid }

    private val recorder = object : Telemetry {
        override fun event(name: String, attrs: Map<String, Any?>) { events += name to attrs }
        override fun error(name: String, t: Throwable?, attrs: Map<String, Any?>) {
            events += name to attrs + ("error" to t?.javaClass?.simpleName)
            mark("error $name $attrs ${t?.javaClass?.simpleName}")
        }
    }

    private fun startShift() {
        val start = Intent(app, CaptureService::class.java)
            .setAction(CaptureIntents.ACTION_START_SHIFT)
            .putExtra(CaptureIntents.EXTRA_TRIGGER, Trigger.APP_BUTTON.name)
            .putExtra(CaptureIntents.EXTRA_FROM_VISIBLE_UI, true)
        app.startForegroundService(start)
        waitFor(15_000, "the shift to start listening") { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
    }

    private fun quiet(ms: Int) = ShortArray(ms * 16)

    private fun mark(what: String) {
        timeline += "%6.1f s  %s".format((System.nanoTime() - t0) / 1e9, what)
    }

    private fun waitFor(timeoutMs: Long, what: String = "condition", cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            if (cond()) return
            Thread.sleep(250)
        }
        throw AssertionError("timed out after ${timeoutMs / 1000} s waiting for $what\n  " + timeline.joinToString("\n  ") +
            "\n  events: " + events.map { it.first }.distinct())
    }

    private fun reachable(url: String) = runCatching {
        http.newCall(Request.Builder().url(url).build()).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    /** The test APK's models and clips to files: models where `CaptureSdk` looks, clips under [root]. */
    private fun unpackAssets() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun unpack(path: String, to: File) {
            val children = assets.list(path).orEmpty()
            if (children.isEmpty()) {
                if (to.isFile) return
                to.parentFile!!.mkdirs()
                assets.open(path).use { i -> to.outputStream().use { i.copyTo(it) } }
            } else children.forEach { unpack("$path/$it", File(to, it)) }
        }
        unpack("models", File(app.noBackupFilesDir, "models"))
        unpack("replay/clips", File(root, "assets/replay/clips"))
    }

    private companion object {
        const val TAG = "HandsFreeE2E"
        /** Talk lines 1..7 in samantha's voice are ~35 s: past the first 30 s chunk. */
        const val TALK_LINES = 7
    }
}
