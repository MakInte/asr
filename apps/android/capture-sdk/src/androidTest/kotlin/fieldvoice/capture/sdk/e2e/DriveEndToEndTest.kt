package fieldvoice.capture.sdk.e2e

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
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
import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.security.AndroidSecurity
import fieldvoice.security.KeystoreDeviceKey
import fieldvoice.core.model.review.TranscriptCheck
import fieldvoice.core.model.review.VerifyStatus
import fieldvoice.storage.db.CheckState
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.VoiceReviewState
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.sync.api.HazardFlagCreate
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * A crew truck's shift, end to end, against the dev stack (deploy/, stub reports pinned to `hazard-urgent`),
 * with the emulator's GPS driven like a car by the host's drive controller (tools/drive/controller.py).
 *
 * The real capture service, trail, uploader, result fetch, voice review, outbox and device event stream,
 * signed in as `worker`; the dispatcher is `supervisor` on the host. The shift:
 *
 *  1. Parked in the yard, then out at 45 mph to a stop sign, a full stop, north at 40 mph.
 *  2. East along Elm Street at 25 mph; the worker sees a wire down and, slowing to 10 mph, reports it
 *     hands-free ("okay field voice" → "this is urgent" → report → "stop recording"), parking at it. The
 *     phone reads the result back and the worker says "yes confirm": a `wire_down` fault every crew sees.
 *  3. Filing the same hazard again by hand is caught as a possible duplicate; a tree on the line is filed.
 *  4. Dispatch reports a roadblock ahead: the phone's stream gets `crew_alert` (the server knows it is near
 *     from the trail the report uploaded). Dispatch gives the tree to the worker's crew in a work order: the
 *     stream gets `work_order` and `hazard_flag`, and the fault reads `assigned`.
 *  5. Away at 35 mph: the faults list's distance to the tree grows, and a small radius no longer has it.
 *  6. The server's view: the trail it stored (points, speeds, gaps), the faults, and patrol coverage of the
 *     zone's spans, per street.
 *
 * What it measures and reports instead of hiding (the report goes to the host, build/drive-report.json):
 * when the trail reaches the server (the urgent lead-in, the report, and shift batches, which the controller
 * turns on for the org), whether the urgent fast path placed its fault, how far apart IDLE-mode fixes are at speed and what that does to coverage, and that the emulator's
 * GPS has no heading. Run with tools/e2e-drive.sh, alone in its process (it configures CaptureSdk).
 */
@RunWith(AndroidJUnit4::class)
class DriveEndToEndTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val args = InstrumentationRegistry.getArguments()
    private val origin = args.getString("fvPublicUrl") ?: "http://localhost:8088"
    private val voice = args.getString("fvVoice") ?: "samantha"
    private val root = File(app.noBackupFilesDir, "drive")
    private val clips by lazy { ClipSource(File(root, "assets/replay/clips")) }
    private val ctl = DriveController(args.getString("fvDriveUrl") ?: "http://localhost:8099")
    private val events = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    private val timeline = CopyOnWriteArrayList<String>()
    private val changes = CopyOnWriteArrayList<Pair<Long, String>>()
    private val fixes = CopyOnWriteArrayList<Location>()
    /** The drive detector's flips (T7.6), with System.nanoTime(). */
    private val driving = CopyOnWriteArrayList<Pair<Long, Boolean>>()
    private val t0 = System.nanoTime()
    private val report = JSONObject()
    private var mic: LiveFixtureMic? = null
    private var scope: CoroutineScope? = null
    private var gps: LocationListener? = null
    /** While set, the worker answers "yes confirm" each time the phone stops talking to wait for a command. */
    @Volatile private var answerPrompts = false
    private lateinit var identity: EnrolledIdentity

    @Before fun setUp() {
        val password = args.getString("fvDevPassword")
        assumeTrue("no fvDevPassword: run tools/e2e-drive.sh", !password.isNullOrEmpty())
        assumeTrue("no API at $origin: run tools/e2e-drive.sh", reachable("$origin/healthz"))
        assumeTrue("no drive controller: run tools/e2e-drive.sh (it starts it and adb reverse tcp:8099)", ctl.reachable())
        assumeTrue("CaptureSdk is already configured in this process: run this test alone", !CaptureSdk.isConfigured)
        unpackAssets()
        assumeTrue("models not in the test APK: run tools/fetch-models.sh, then rebuild", Listening.available(File(app.noBackupFilesDir, "models")))
        // The seal chain stays: the install id and key do, so sign-in gets the same device_id back, and the
        // server refuses a seal seq that device already used (seal_conflict).
        val sealChain = File(app.noBackupFilesDir, "fieldvoice/seal_chain.json")
        val chain = sealChain.takeIf { it.exists() }?.readBytes()
        File(app.noBackupFilesDir, "fieldvoice").deleteRecursively()
        chain?.let { sealChain.parentFile!!.mkdirs(); sealChain.writeBytes(it) }
        listOf("", "-wal", "-shm", "-journal").forEach { File(app.noBackupFilesDir, FieldVoiceDatabase.NAME + it).delete() }

        identity = signIn(password!!)
        CaptureSdk.micForTests = { clock, sink -> LiveFixtureMic(clock, sink).also { mic = it } }
        CaptureSdk.configure(
            app,
            CaptureSdkConfig(
                tool = SessionManifest.Tool("fieldcrew", "e2e-drive", "utility.v1"),
                consentNoticeVersion = "test-notice",
                enrolment = { identity },
                uploadClient = { clients.upload },
                uploadTrust = { DeviceUploadTrust(deviceKey, pins) },
                readClient = { clients.read },
                telemetry = recorder,
                // The controller turns shift_trail_upload on for the org: the drive is minutes, not hours.
                shiftTrailPeriodMs = 20_000L,
            ),
        )
        assertTrue("startup recovery", CaptureSdk.awaitRecovery(10_000))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { s ->
            s.launch { CaptureSdk.serverChanges.collect { changes += System.nanoTime() to it; mark("stream: $it") } }
            s.launch { CaptureSdk.driving.collect { driving += System.nanoTime() to it; mark("driving: $it") } }
        }
        listenToGps()
    }

    @After fun tearDown() {
        gps?.let { (app.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) }
        if (CaptureSdk.isConfigured && CaptureSdk.shift.value.phase != UiPhase.OFF) {
            CaptureSdk.stopShift()
            waitFor(10_000) { CaptureSdk.shift.value.phase == UiPhase.OFF }
        }
        scope?.cancel()
        CaptureSdk.micForTests = null
        report.put("timeline", JSONArray(timeline))
        runCatching { println("$TAG report: " + ctl.report(report)) }.onFailure { println("$TAG report not sent: $it") }
        println("$TAG timeline:\n  " + timeline.joinToString("\n  "))
    }

    @Test fun aCrewTrucksShift() {
        val setup = ctl.setup(identity.userId, identity.deviceId)
        report.put("setup", setup)
        mark("dispatch set up storm ${setup.getString("storm_event_id")}, crew ${setup.getString("crew_id")}, zone ${setup.getString("zone_id")}")
        val site = setup.getJSONArray("site").let { doubleArrayOf(it.getDouble(0), it.getDouble(1)) }

        startShift()
        waitFor(30_000, "the device event stream to connect (RESYNC)") { changes.any { it.second == CaptureSdk.RESYNC } }
        // In the yard: a fix at the depot before the truck moves.
        waitFor(30_000, "a GPS fix at the yard") { fixes.lastOrNull()?.let { distanceTo(it, setup.legStart("depart")) < 30 } == true }
        Thread.sleep(10_000)

        // 1. Out of the yard.
        assertTrue("parked in the yard: the check's editor shows (T7.6)", !CaptureSdk.driving.value)
        val departNs = System.nanoTime()
        val depart = drive("depart")
        val departFixes = fixesSince(depart.startedAt)
        val top = departFixes.maxOfOrNull { it.speed } ?: 0f
        report.put("depart", depart.json.put("phone_fixes", departFixes.size).put("phone_top_speed_mps", top.toDouble())
            .put("phone_fixes_with_bearing", departFixes.count { it.hasBearing() && it.bearing != 0f })
            .put("phone_mock_fixes", departFixes.count { it.isMockCompat() }))
        assertTrue("the phone saw 45 mph (~20.1 m/s): top $top", top in 19f..21f)
        assertTrue("the phone saw the stop at the sign", stoppedAfterMoving(departFixes))
        mark("depart: ${departFixes.size} fixes on the phone, top %.1f m/s".format(top))
        // T7.6: the drive detector hides the check's editor at 45 mph.
        val movedAt = driving.firstOrNull { it.first >= departNs && it.second }?.first
        report.getJSONObject("depart").put("driving_after_ms", movedAt?.let { (it - departNs) / 1_000_000 })
        assertTrue("the drive detector saw the truck moving: $driving", movedAt != null)

        // 2. Elm Street: the worker reports the wire down while slowing, and parks at it.
        val sid = reportWhileApproaching(site)
        val confirmed = confirmByVoice(sid)
        report.put("voice_report", JSONObject().put("session_id", sid).put("report_id", confirmed.reportId)
            .put("report_type", confirmed.reportType).put("urgent", confirmed.urgent))
        val here = fixes.last()
        assertTrue("parked at the site: ${distanceTo(here, site)} m", distanceTo(here, site) < 15)
        checkByVoice(sid)

        // The server's trail and faults after the report's upload.
        val trail = ctl.trail()
        report.put("trail_after_report", trail)
        mark("server trail: $trail")
        assertTrue("the report uploaded the trail: $trail", trail.optInt("points") > 0)
        assertTrue("the trail has the truck's speed: $trail", trail.optDouble("max_speed_mps", 0.0) >= 4.0)
        val wire = flagsNear(here, 200.0).firstOrNull { it.reportId == confirmed.reportId }
        checkNotNull(wire) { "no fault from the confirmed report near the truck: ${flagsNear(here, 200.0)}" }
        assertEquals("wire_down", wire.hazardType)
        assertEquals(Severity.CRITICAL, wire.severity)
        assertTrue("the worker filed it: $wire", wire.identifiedByMe)
        assertTrue("it is where the truck is: ${wire.distanceM}", (wire.distanceM ?: 999.0) < 30.0)
        val faults = ctl.faults()
        report.put("faults_after_report", faults)
        val fast = fastPath(faults, sid)
        report.put("fast_path", fast)
        mark("wire_down ${wire.id} at ${wire.distanceM} m; fast path: $fast")
        // The urgent lead-in carries the fix from before the report, so the fast path placed its fault.
        assertTrue("the urgent fast path placed its fault: $fast", fast.getJSONArray("placed_faults").length() >= 1)

        // 3. By hand: the same hazard again is a possible duplicate; a tree on the line is new.
        val point = GeoPoint("Point", listOf(here.longitude, here.latitude))
        val again = clients.read.createHazardFlag(HazardFlagCreate("wire_down", Severity.HIGH, point, "wire down by the truck"))
        val dup = again as? ApiFailure.Http
        assertTrue("filing it again: $again", dup?.status == 409 && dup.problem?.code == "possible_duplicate")
        assertTrue("the duplicate names the report's fault", dup!!.problem!!.existing.orEmpty().any { it.id == wire.id })
        mark("same hazard again: 409 possible_duplicate (${wire.id})")
        val treeAt = GeoPoint("Point", listOf(here.longitude + 0.0003, here.latitude)) // ~25 m on
        val treeRes = clients.read.createHazardFlag(HazardFlagCreate("tree_on_line", Severity.MEDIUM, treeAt, "limb on the secondary"), "drive-tree-${identity.deviceId.take(8)}-${System.currentTimeMillis()}")
        val tree = (treeRes as? ApiResult.Ok)?.value ?: error("filing the tree: $treeRes")
        assertEquals(FaultStatus.REPORTED, tree.status)
        mark("tree_on_line ${tree.id} filed")

        // 4. Dispatch: a roadblock ahead, then a work order for the tree.
        val beforeAlert = System.nanoTime()
        val alert = ctl.crewAlert()
        report.put("crew_alert", JSONObject().put("id", alert.getString("id")).put("notified", alert.getInt("notified")))
        assertTrue("the server found the truck near the roadblock: $alert", alert.getInt("notified") >= 1)
        val alertLatency = waitForChange("crew_alert", beforeAlert, 30_000)
        report.getJSONObject("crew_alert").put("stream_latency_ms", alertLatency)

        val beforeWo = System.nanoTime()
        val wo = ctl.workOrder(tree.id)
        val woLatency = waitForChange("work_order", beforeWo, 30_000)
        val flagLatency = waitForChange("hazard_flag", beforeWo, 30_000)
        val assigned = (clients.read.getHazardFlag(tree.id) as? ApiResult.Ok)?.value ?: error("reading the tree back")
        assertEquals(FaultStatus.ASSIGNED, assigned.status)
        assertEquals(FaultStatus.ASSIGNED, assigned.history.last().to)
        report.put("work_order", JSONObject().put("id", wo.getString("id")).put("status", wo.getString("status"))
            .put("work_order_latency_ms", woLatency).put("hazard_flag_latency_ms", flagLatency))
        mark("work order ${wo.getString("id")}: tree assigned")

        // 5. Away: the tree falls behind.
        val distances = mutableListOf<Double>()
        val away = drive("away") {
            val f = fixes.lastOrNull() ?: return@drive
            flagsNear(f, 5_000.0).firstOrNull { it.id == tree.id }?.distanceM?.let { distances += it }
        }
        val end = fixes.last()
        val stillNear = flagsNear(end, 200.0).any { it.id == tree.id }
        report.put("away", away.json.put("tree_distances_m", JSONArray(distances)).put("tree_within_200m_at_end", stillNear))
        assertTrue("distance samples while driving away: $distances", distances.size >= 5)
        assertTrue("the tree fell behind: $distances", distances.last() - distances.first() > 1_000)
        assertTrue("a 200 m radius no longer has it", !stillNear)
        mark("away: tree ${distances.first().toInt()} → ${distances.last().toInt()} m")

        // 6. The server's view at the end of the drive. The org shares the shift trail: the away leg reaches the
        // server in the next shift batch (every 20 s here), with no report.
        var after = ctl.trail()
        waitFor(60_000, "the away leg's trail on the server (a shift batch)") {
            after = ctl.trail(); after.optInt("points") > trail.optInt("points")
        }
        val coverage = ctl.coverage()
        report.put("trail_at_end", after).put("coverage", coverage)
        mark("trail at end: $after; coverage: $coverage")
        assertTrue("the zone has the route's spans: $coverage", coverage.optInt("spans") >= 25)
        assertTrue("some spans were patrolled: $coverage", coverage.optInt("spans_patrolled") > 0)
    }

    // ---- the drive ---------------------------------------------------------------------------------

    private class Leg(val startedAt: Long, val json: JSONObject)

    /** Plays a leg on the host and waits for it, calling [each] about every 5 s while it plays. */
    private fun drive(name: String, each: () -> Unit = {}): Leg {
        val started = SystemClock.elapsedRealtimeNanos()
        val plan = ctl.drive(name)
        mark("drive $name: ${plan.getInt("seconds")} s, ${plan.getInt("metres")} m, top ${plan.getDouble("top_mps")} m/s")
        var last = 0L
        waitFor(plan.getInt("seconds") * 1_000L + 30_000, "the $name leg to finish") {
            if (System.nanoTime() - last > 5_000_000_000L) { last = System.nanoTime(); each() }
            !ctl.driving()
        }
        Thread.sleep(2_000)
        return Leg(started, plan)
    }

    /** The approach leg; the worker starts an urgent report once the site is within 350 m. Returns the Session. */
    private fun reportWhileApproaching(site: DoubleArray): String {
        val m = checkNotNull(mic) { "the service did not open the fixture mic" }
        val started = SystemClock.elapsedRealtimeNanos()
        val plan = ctl.drive("approach")
        mark("drive approach: ${plan.getInt("seconds")} s, ${plan.getInt("metres")} m")
        waitFor(60_000, "the site within 350 m") { fixes.lastOrNull()?.let { distanceTo(it, site) < 350 } == true }
        val speedAtWake = fixes.last().speed
        mark("site ${distanceTo(fixes.last(), site).toInt()} m ahead at %.1f m/s: worker speaks".format(speedAtWake))
        m.say(quiet(800))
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
        waitFor(90_000, "the end phrase to end the report") { CaptureSdk.shift.value.phase == UiPhase.LISTENING }
        mark("report ended")
        answerPrompts = true   // the read-back may start while the truck is still rolling to a stop
        waitFor(plan.getInt("seconds") * 1_000L + 30_000, "the truck to park") { !ctl.driving() }
        val during = fixesSince(started)
        report.put("approach", plan.put("phone_fixes", during.size).put("speed_at_wake_mps", speedAtWake.toDouble())
            .put("phone_top_speed_mps", (during.maxOfOrNull { it.speed } ?: 0f).toDouble()))
        val s = runBlocking { repo.get(sid) }!!
        assertTrue("the urgent keyword marked the report", s.urgentHint)
        return sid
    }

    /**
     * The read-back, "yes confirm" each time the phone stops talking to wait for a command, and the Session
     * DONE. Each prompt is answered a second after it ends: an answer that falls in the phone's re-prompt ("Say
     * yes confirm, or change location") is its own voice by the echo guard, so the worker says it again then.
     */
    private fun confirmByVoice(sid: String): ReportEntity {
        var announced = false
        answerPrompts = true   // the recorder answers each prompt as it ends, whatever this loop is doing (set already)
        try {
            waitFor(240_000, "the report to be read back, confirmed and sent (Session DONE)") {
                val r = runBlocking { repo.observeQueueWithReports().first().reports.firstOrNull { it.sessionId == sid } }
                if (!announced && r?.reviewState == VoiceReviewState.ANNOUNCED) { announced = true; mark("read-back started") }
                runBlocking { repo.get(sid) }?.status == SessionStatus.DONE
            }
        } finally {
            answerPrompts = false
        }
        mark("session DONE")
        val r = checkNotNull(runBlocking { repo.observeQueueWithReports().first().reports.firstOrNull { it.sessionId == sid } })
        assertEquals(ReportStatus.CONFIRMED, r.status)
        return r
    }

    /**
     * T7.6: the urgent report was made at once, so its transcript check comes after it (no due time). The
     * phone reads it out like a report ("Here's what I heard ...") once the truck is parked and the worker
     * says "yes confirm": the words as heard go to the server, which records the Session as verified.
     * Skipped, and said so in the report, against the stub pipeline.
     */
    private fun checkByVoice(sid: String) {
        waitFor(60_000, "the truck parked for the drive detector") { !CaptureSdk.driving.value }
        // The stub stack (FV_STUB_ROTATION) makes reports from canned bundles with no speech to text, so there
        // is no transcript to check: only a stack with the pipeline on (deploy --profile ai) runs this step.
        val first = clients.read.getSessionTranscript(sid)
        if ((first as? ApiFailure.Http)?.problem?.code == "not_transcribed") {
            report.put("transcript_check", JSONObject().put("skipped", "the server has no transcript (stub pipeline)"))
            mark("check: skipped, the stub pipeline has no transcript")
            return
        }
        answerPrompts = true
        try {
            waitFor(180_000, "the after-report check confirmed by voice and acknowledged") {
                runBlocking { repo.check(sid) }?.state == CheckState.ACKED
            }
        } finally {
            answerPrompts = false
        }
        val row = checkNotNull(runBlocking { repo.check(sid) })
        val t = (clients.read.getSessionTranscript(sid) as? ApiResult.Ok)?.value ?: error("reading the transcript back")
        report.put("transcript_check", JSONObject().put("voice_state", row.voiceState.name)
            .put("status", t.verification.status.name).put("mode", t.verification.mode).put("due_at", t.verification.dueAt))
        mark("check: ${t.verification.status} via ${t.verification.mode}")
        assertTrue("an urgent report's check has no due time", row.dueUtcMs == null && t.verification.dueAt == null)
        assertEquals(VerifyStatus.VERIFIED, t.verification.status)
        assertEquals("the words as heard", TranscriptCheck.of(t).text, row.verifiedText)
    }

    /**
     * What the urgent fast path did for [sid]: the report's fault filed before the Session was even finalized
     * (only the fast path does that; confirming may since have classified it and moved it to the pin), and
     * whether it was `unplaced` at the open first (no fix yet: the lead-in placed it moments later).
     */
    private fun fastPath(faults: JSONObject, sid: String): JSONObject {
        val reports = faults.getJSONArray("reports").objects().filter { it.optString("session_id") == sid }
        val ids = reports.map { it.getString("id") }.toSet()
        val audit = faults.getJSONArray("audit").objects()
        val finalized = audit.firstOrNull { it.optString("action") == "session.finalized" && it.optString("subject") == sid }
            ?.optString("at") ?: "9999"
        val unplacedAt = audit.firstOrNull { it.optString("action") == "fault.fast_path_unplaced" && it.optString("subject") == sid }
            ?.optString("at")
        val placed = faults.getJSONArray("flags").objects().filter { f ->
            f.optString("report_id") in ids && audit.any {
                it.optString("action") == "fault.reported" && it.optString("subject") == f.optString("id") && it.optString("at") < finalized
            }
        }
        return JSONObject().put("placeholder_reports", reports.count { it.optBoolean("placeholder") })
            .put("placed_faults", JSONArray(placed)).put("unplaced_at_open", unplacedAt != null)
            .put("classified", audit.count { a -> a.optString("action") == "fault.classified" && placed.any { it.optString("id") == a.optString("subject") } })
    }

    private fun flagsNear(f: Location, radiusM: Double): List<HazardFlag> =
        when (val r = clients.read.listHazardFlags(f.latitude, f.longitude, radiusM)) {
            is ApiResult.Ok -> r.value.flags
            else -> error("listHazardFlags: $r")
        }

    private fun waitForChange(type: String, since: Long, timeoutMs: Long): Long {
        waitFor(timeoutMs, "a `$type` event on the device stream") { changes.any { it.first > since && it.second == type } }
        val at = changes.first { it.first > since && it.second == type }.first
        return (at - since) / 1_000_000
    }

    // ---- GPS as the phone sees it ------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun listenToGps() {
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val l = LocationListener { fixes += it }
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, l, Looper.getMainLooper())
        gps = l
    }

    private fun fixesSince(nanos: Long): List<Location> = fixes.filter { it.elapsedRealtimeNanos >= nanos - 1_000_000_000L }

    private fun stoppedAfterMoving(fs: List<Location>): Boolean {
        val firstMoving = fs.indexOfFirst { it.speed > 5f }
        if (firstMoving < 0) return false
        val after = fs.drop(firstMoving)
        var run = 0
        var best = 0
        for (f in after) { run = if (f.speed < 0.3f) run + 1 else 0; best = max(best, run) }
        return best >= 4 && after.drop(after.indexOfFirst { it.speed < 0.3f }).any { it.speed > 5f }
    }

    private fun Location.isMockCompat(): Boolean = if (Build.VERSION.SDK_INT >= 31) isMock else @Suppress("DEPRECATION") isFromMockProvider

    private fun distanceTo(f: Location, lonLat: DoubleArray): Float {
        val out = FloatArray(1)
        Location.distanceBetween(f.latitude, f.longitude, lonLat[1], lonLat[0], out)
        return out[0]
    }

    private fun JSONObject.legStart(name: String): DoubleArray =
        getJSONObject("legs").getJSONObject(name).getJSONArray("start").let { doubleArrayOf(it.getDouble(0), it.getDouble(1)) }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    // ---- sign-in (as HandsFreeEndToEndTest) --------------------------------------------------------

    private val config by lazy { AuthConfig.forDevStack(origin) }
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val secrets by lazy { AndroidSecurity.create(app).secrets }
    private val deviceKey by lazy { KeystoreDeviceKey(app) }
    private val auth by lazy {
        AuthManager(secrets, TokenEndpoint(http, config.endpoints, config.clientId, SenderConstraint.Dpop(DpopSigner(deviceKey))))
    }
    private val clients by lazy { ApiClients(config, http, auth) }
    private val pins by lazy { ReceiptKeyPins(secrets) }
    private val enrolment: DeviceEnrolment by lazy {
        DeviceEnrolment(
            store = secrets, read = clients.read, deviceKey = deviceKey, pins = pins,
            info = DeviceInfo(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, "e2e-drive"),
        )
    }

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

    private val recorder = object : Telemetry {
        override fun event(name: String, attrs: Map<String, Any?>) {
            events += name to attrs
            // The voice dialog and the approach alert in the timeline: they share the speaker and the mic.
            if (name.startsWith("review_") || name.startsWith("fault_approach") || name.startsWith("shift_trail")) mark("event $name $attrs")
            if (answerPrompts && name == "review_prompt_done" && attrs["state"] == "AwaitingCommand") {
                val m = mic ?: return
                mark("worker says \"yes confirm\"")
                // A second's pause, as a worker takes, past the echo tail (700 ms) of the hint's own "yes confirm".
                m.say(quiet(1_000))
                m.say(clips.keyword("confirm.yes_confirm", voice))
            }
        }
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
        mark("shift listening")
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
        const val TAG = "DriveE2E"
        const val TALK_LINES = 7
    }
}
