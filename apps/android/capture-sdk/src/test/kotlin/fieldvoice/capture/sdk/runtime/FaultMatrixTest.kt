package fieldvoice.capture.sdk.runtime

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.state.CaptureEvent
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.core.audio.AudioCapture
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.chunk.ChunkFiles
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.Sealer
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.ShiftStatus
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.upload.LeaseOwners
import fieldvoice.sync.upload.SessionUploader
import fieldvoice.sync.upload.SyncOutcome
import fieldvoice.sync.upload.UploadIdentity
import fieldvoice.sync.upload.UploadScheduler
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordRole
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BOOT = 4
private const val FRAMES_PER_S = 16_000L

/**
 * The 08 §9.3 fault matrix on the JVM (T2.9): one run per state of 08 §2.6, the process "dies" (the
 * controller is abandoned mid-shift, or a [Death] error is thrown inside an effect, which nothing
 * catches, so the files are left exactly as a kill leaves them), then a fresh [StartupRecovery] runs
 * over the same files, Room database and snapshot store, with an empty in-memory trail, as a cold start
 * does.
 *
 * Each run asserts what 08 §9.3 asks: no lost sealed audio; ≤ 2 s lost for the open Session; the right
 * alert (and shift row); no auto-restart (recovery has no way to reach capture: only [alerts]); uploads
 * queued and completing after recovery. The device versions (adb kill, `cmd activity stop-app`, `pm
 * revoke`, reboot) are in app-fieldcrew's androidTest `FaultMatrixDeviceTest`; the Samsung OEM kill is
 * **[HW]** and not run.
 */
@RunWith(RobolectricTestRunner::class)
class FaultMatrixTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Thrown where the process dies: an `Error`, so the controller's effect guard doesn't catch it. */
    private class Death : Error("process death")

    private class FakeTrail : TrailControl {
        override val trail = LocationTrail()
        override val permission = "fine"
        override fun start(mode: LocationMode) = true
        override fun setMode(mode: LocationMode) {}
        override fun stop() {}
    }

    private class NoHost : CaptureHost {
        override fun publish(model: CaptureModel) {}
        override fun wakeLock(on: Boolean, timeoutMs: Long) {}
        override fun stopService() {}
    }

    private class Kicks : UploadScheduler {
        val log = CopyOnWriteArrayList<String>()
        override fun kick(id: String, urgent: Boolean) { log += "kick:$id" }
        override fun kickAll() { log += "all" }
    }

    private val clock = VirtualClock(monoNs = 3 * 60 * MINUTE, boot = BOOT)
    private val pkgDir by lazy { File(tmp.root, "pkg") }

    @Volatile private var dieOnManifest = false
    @Volatile private var dieOnAudioStart = false

    /** The file cipher of the process that dies: it can be told to die writing a manifest. */
    private val dyingCipher = object : FileCipher by PlaintextFileCipher {
        override fun openAppend(f: File, aad: ByteArray): AppendSink {
            if (dieOnManifest && String(aad).endsWith("|manifest.json")) throw Death()
            return PlaintextFileCipher.openAppend(f, aad)
        }
    }

    private val store by lazy { SessionFileStore(pkgDir, dyingCipher) }
    private val db by lazy { FieldVoiceDatabase.open(ApplicationProvider.getApplicationContext(), FrameworkSQLiteOpenHelperFactory(), File(tmp.root, "fv.db")) }
    private val repo by lazy { SessionRepository(db, onIllegal = { error(it) }) }
    private val trail = FakeTrail()
    private val kicks = Kicks()
    private val snapshots = MemorySnapshotStore()
    private lateinit var fixture: FixtureAudioCapture

    @After fun tearDown() = db.close()

    private val identity = CaptureIdentity(
        tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
        app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
        device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "Google", "Pixel 8", 36, 4096),
        userId = CaptureIdentity.UNENROLLED_USER,
        privacy = PrivacyDefaults.placeholder(),
        locale = "en-US",
    )

    private fun controller(seconds: Int = 120): CaptureController {
        fixture = FixtureAudioCapture(clock, TestAudio.sine(seconds * FRAMES_PER_S.toInt(), hz = 440.0))
        val capture = object : AudioCapture by fixture {
            override fun start(cfg: CaptureConfig, reason: EpochReason) =
                if (dieOnAudioStart) throw Death() else fixture.start(cfg, reason)
        }
        var drained = 0
        return CaptureController(
            capture = capture,
            signals = { fixture.signalLog.let { l -> l.subList(drained, l.size).toList().also { drained = l.size } } },
            clock = clock, reducer = CaptureReducer(CaptureParams(), UlidGenerator(clock, Random(5))),
            store = store, cipher = dyingCipher, trail = trail, host = NoHost(), identity = identity,
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Chicago" },
            index = RoomSessionIndex({ repo }, store), uploads = kicks, snapshots = snapshots,
        )
    }

    private fun CaptureController.play(ms: Int) {
        repeat(ms / 250) {
            fixture.runFor(250)
            tick()
        }
    }

    // ---- the next process ---------------------------------------------------------------------------

    private val posted = mutableListOf<Pair<RecoveryAlert, Long?>>()

    private fun recover(
        exit: ExitKind = ExitKind.KILLED,
        boot: Int = BOOT,
        monoNow: Long = clock.mono().value,
        micGranted: Boolean = true,
        notificationsOn: Boolean = true,
    ): RecoveryOutcome {
        kicks.log.clear()
        // A cold start: a new file store and cipher over the same files, an empty in-memory trail.
        val freshStore = SessionFileStore(pkgDir, PlaintextFileCipher)
        return StartupRecovery(
            snapshots = snapshots,
            recoverPackages = { SessionCatalog(freshStore).recoverUnsealed(LocationTrail()) },
            index = RoomSessionIndex({ repo }, freshStore),
            kickUploads = { kicks.kickAll() },
            alerts = { a, saved -> posted += a to saved; notificationsOn },
            bootCount = { boot },
            monoNowNs = { monoNow },
            micGranted = { micGranted },
        ).run(snapshots.load(), exit)
    }

    private fun row(sid: SessionId) = runBlocking { repo.get(sid.value)!! }
    private fun shiftRow(id: String) = runBlocking { db.shifts().get(id)!! }

    private fun startIdle(c: CaptureController): String {
        c.startShift(Trigger.APP_BUTTON)
        c.play(1_000)
        assertIs<CaptureState.Idle>(c.model.value.state)
        return c.model.value.shift!!.id.value
    }

    /** One complete button Session; returns its id and its manifest digest. */
    private fun sealedSession(c: CaptureController, ms: Int = 3_000): Pair<SessionId, String> {
        c.recordNow(Trigger.APP_BUTTON)
        val id = (c.model.value.state as CaptureState.Recording).session
        c.play(ms)
        c.stopRecording(Trigger.APP_BUTTON)
        c.play(500)
        assertEquals(SessionStatus.SEALED, row(id).status)
        return id to store.manifestSha256(id)!!
    }

    private fun assertStillSealed(id: SessionId, digest: String) {
        assertEquals(digest, store.manifestSha256(id), "a sealed Session must not change")
        assertTrue(Sealer(SessionFileStore(pkgDir, PlaintextFileCipher), { _, _ -> emptyList() }, { _, _, _ -> emptyList() }).verify(id))
    }

    private fun assertNoSnapshot() = assertNull(snapshots.load(), "recovery resets the snapshot to Off")

    // ---- one run per 08 §2.6 state ------------------------------------------------------------------

    @Test fun `off - nothing to recover, nothing posted`() {
        val c = controller()
        startIdle(c)
        c.stopShift(Trigger.APP_BUTTON)
        assertNull(snapshots.load(), "Off clears the snapshot")
        val out = recover()
        assertEquals(RecoveryPlan.NOTHING, out.plan)
        assertTrue(posted.isEmpty())
        assertEquals(listOf("all"), kicks.log, "pending uploads are queued on every start")
    }

    @Test fun `starting - shift interrupted, tap to resume`() {
        val c = controller()
        dieOnAudioStart = true
        assertFailsWith<Death> { c.startShift(Trigger.APP_BUTTON) }
        assertEquals("starting", snapshots.load()!!.state)
        val shift = snapshots.load()!!.shiftId!!

        val out = recover()
        assertEquals(listOf(RecoveryAlert.TAP_TO_RESUME to (null as Long?)), posted)
        assertTrue(out.alertPosted)
        assertEquals(ShiftStatus.INTERRUPTED, shiftRow(shift).status)
        assertNoSnapshot()
    }

    @Test fun `idle - OEM kill posts tap to resume, sealed audio untouched`() {
        val c = controller()
        val shift = startIdle(c)
        val (done, digest) = sealedSession(c)
        c.play(2_000) // killed while listening
        assertEquals("idle", snapshots.load()!!.state)

        val out = recover(ExitKind.KILLED)
        assertEquals(listOf(RecoveryAlert.TAP_TO_RESUME to (null as Long?)), posted)
        assertTrue(out.sealed.isEmpty(), "idle audio is never stored, so nothing is left to seal")
        assertStillSealed(done, digest)
        assertEquals(ShiftStatus.INTERRUPTED, shiftRow(shift).status)
        assertEquals(listOf("all"), kicks.log)
        assertNoSnapshot()
    }

    @Test fun `idle - Task Manager stop (F8) ends the shift without a resume nag`() {
        val c = controller()
        val shift = startIdle(c)
        c.play(1_000)
        val out = recover(ExitKind.USER_STOP)
        assertEquals(RecoveryPlan(shiftInterrupted = false, alert = null), out.plan)
        assertTrue(posted.isEmpty())
        assertEquals(ShiftStatus.ENDED, shiftRow(shift).status)
        assertNoSnapshot()
    }

    @Test fun `recording - at most 2 s lost, PROCESS_DEATH, recording interrupted, released parts rebuilt, uploads finish`() {
        val c = controller()
        val shift = startIdle(c)
        val (done, digest) = sealedSession(c)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(36_000) // one full 30 s chunk (its part released) and an open part
        val audioDir = store.dir(rec.session).audio
        assertEquals(1, audioDir.list()!!.count { ChunkFiles.isPart(it) }, "only the open part is left")
        assertTrue(File(audioDir, ChunkFiles.flacName(1)).exists())
        val headAtDeath = fixture.ring.writePos().value
        assertEquals("recording", snapshots.load()!!.state)
        assertEquals(rec.session.value, snapshots.load()!!.sessionId)

        val out = recover(ExitKind.KILLED)

        val sealed = assertIs<SealResult.Sealed>(out.sealed[rec.session])
        val m = sealed.manifest
        assertEquals(EndReason.PROCESS_DEATH, m.end.reason)
        assertEquals(listOf(1, 2), m.audio.chunks.map { it.seq }, "chunk 1 from its FLAC + logged event, chunk 2 from the open part")
        val lostFrames = headAtDeath - m.end.frame
        assertTrue(lostFrames in 0..2 * FRAMES_PER_S, "lost ${lostFrames / 16} ms of the open Session (≤ 2 s)")
        assertEquals(0, audioDir.list()!!.count { ChunkFiles.isPart(it) }, "sealed: every part released")
        assertStillSealed(done, digest)

        assertEquals(listOf(RecoveryAlert.RECORDING_INTERRUPTED to m.durationMs), posted)
        assertEquals(SessionStatus.SEALED, row(rec.session).status)
        assertEquals(EndReason.PROCESS_DEATH, row(rec.session).endReason)
        assertEquals(ShiftStatus.INTERRUPTED, shiftRow(shift).status)
        assertEquals(listOf("all"), kicks.log)
        assertNoSnapshot()

        // Airplane mode at first: the queued upload waits (retry), then completes once online.
        val offline = SessionUploader(repo, SessionFileStore(pkgDir, PlaintextFileCipher), {
            UploadClient(okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1").port(9).addPathSegments("api/v1/").build(), OkHttpClient(), { "t" })
        }, { UploadIdentity("user-1", "dev-1") }, { null })
        assertIs<SyncOutcome.Retry>(runBlocking { offline.syncOnce(rec.session.value, LeaseOwners.WORKER) })
        CaptureRoomUploadTest.AcceptingServer().use { server ->
            val up = SessionUploader(repo, SessionFileStore(pkgDir, PlaintextFileCipher), { server.client() }, { UploadIdentity("user-1", "dev-1") }, { server.trust() })
            for (id in listOf(done, rec.session)) {
                assertEquals(SyncOutcome.Done, runBlocking { up.syncOnce(id.value, LeaseOwners.WORKER) })
                assertEquals(SessionStatus.UPLOADED, row(id).status)
            }
        }
    }

    @Test fun `a released chunk whose FLAC no longer matches its logged digest is not sealed`() {
        val c = controller()
        startIdle(c)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(32_000)
        val flac = File(store.dir(rec.session).audio, ChunkFiles.flacName(1))
        flac.writeBytes(flac.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })

        val out = recover()
        assertIs<SealResult.Unrecoverable>(out.sealed[rec.session], "chunk 1 is left out, so seqs aren't 1..n")
        assertEquals(SessionStatus.FAILED, row(rec.session).status)
    }

    @Test fun `closing - sealed with the stored reason, nothing lost`() {
        val c = controller()
        val shift = startIdle(c)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(4_000)
        val epoch = c.model.value.shift!!.epoch!!
        val head = fixture.ring.writePos()
        val det = Detection(Keyword("end.test", KeywordRole.END, "end report"), null, "sherpa-onnx", "kws-test", epoch, FramePos(head.value - 8_000), head)
        c.dispatch(CaptureEvent.KeywordDetected(clock.mono(), det, head))
        c.play(1_000) // end confirmed after 0.7 s of silence: Closing, continue window open
        assertIs<CaptureState.Closing>(c.model.value.state)
        assertEquals(SessionStatus.CLOSING, row(rec.session).status)
        assertEquals("closing", snapshots.load()!!.state)

        val out = recover()
        val m = assertIs<SealResult.Sealed>(out.sealed[rec.session]).manifest
        assertEquals(EndReason.END_PHRASE, m.end.reason, "the end was known: nothing lost")
        assertEquals(EndReason.END_PHRASE, row(rec.session).endReason)
        assertEquals(listOf(RecoveryAlert.TAP_TO_RESUME to m.durationMs), posted)
        assertEquals(ShiftStatus.INTERRUPTED, shiftRow(shift).status)
    }

    @Test fun `finalizing - the seal is re-run and keeps the button reason`() {
        val c = controller()
        startIdle(c)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(3_000)
        dieOnManifest = true // dies inside Sealer.seal, after `end` and the trail, before the manifest
        assertFailsWith<Death> { c.stopRecording(Trigger.APP_BUTTON) }
        assertEquals("finalizing", snapshots.load()!!.state)
        assertNull(store.readManifest(rec.session))
        dieOnManifest = false

        val out = recover()
        val m = assertIs<SealResult.Sealed>(out.sealed[rec.session]).manifest
        assertEquals(EndReason.BUTTON, m.end.reason)
        assertEquals(SessionStatus.SEALED, row(rec.session).status)
        assertEquals(listOf(RecoveryAlert.TAP_TO_RESUME to m.durationMs), posted)
    }

    @Test fun `paused - tap to resume after a pause with auto-resume, nothing after a manual pause`() {
        val c = controller()
        startIdle(c)
        c.dispatch(CaptureEvent.Pause(clock.mono(), resumeAt = clock.mono() + 600 * 1_000_000_000L))
        assertEquals("paused", snapshots.load()!!.state)
        assertTrue(snapshots.load()!!.autoResume)
        recover()
        assertEquals(listOf(RecoveryAlert.TAP_TO_RESUME to (null as Long?)), posted)

        posted.clear()
        val c2 = controller()
        val shift = startIdle(c2)
        c2.dispatch(CaptureEvent.Pause(clock.mono(), resumeAt = null))
        assertFalse(snapshots.load()!!.autoResume)
        val out = recover()
        assertTrue(posted.isEmpty(), "the worker paused it on purpose")
        assertEquals(RecoveryPlan(shiftInterrupted = true, alert = null), out.plan)
        assertEquals(ShiftStatus.INTERRUPTED, shiftRow(shift).status)
    }

    @Test fun `stopping - pending seals finish, shift ENDED, no alert`() {
        val c = controller()
        val shift = startIdle(c)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(3_000)
        dieOnManifest = true
        assertFailsWith<Death> { c.stopShift(Trigger.APP_BUTTON) }
        assertEquals("stopping", snapshots.load()!!.state)
        dieOnManifest = false

        val out = recover()
        assertEquals(EndReason.SHIFT_STOP, assertIs<SealResult.Sealed>(out.sealed[rec.session]).manifest.end.reason)
        assertTrue(posted.isEmpty())
        assertEquals(ShiftStatus.ENDED, shiftRow(shift).status)
    }

    // ---- the other fault rows -----------------------------------------------------------------------

    @Test fun `Task Manager stop while recording - Session sealed, shift ENDED, no nag`() {
        val c = controller()
        val shift = startIdle(c)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(5_000)
        val out = recover(ExitKind.USER_STOP)
        assertIs<SealResult.Sealed>(out.sealed[rec.session])
        assertTrue(posted.isEmpty())
        assertEquals(ShiftStatus.ENDED, shiftRow(shift).status)
        assertEquals(SessionStatus.SEALED, row(rec.session).status)
    }

    @Test fun `mic permission revoked (process killed) - Session sealed, permission alert`() {
        val c = controller()
        startIdle(c)
        c.recordNow(Trigger.APP_BUTTON)
        val rec = c.model.value.state as CaptureState.Recording
        c.play(3_000)
        val out = recover(ExitKind.PERMISSION_CHANGE, micGranted = false)
        assertIs<SealResult.Sealed>(out.sealed[rec.session])
        assertEquals(listOf(RecoveryAlert.PERMISSION_LOST), posted.map { it.first })
    }

    @Test fun `notification permission revoked - the alert can't show, the outcome says so`() {
        val c = controller()
        startIdle(c)
        val out = recover(notificationsOn = false)
        assertEquals(RecoveryAlert.TAP_TO_RESUME, out.plan.alert)
        assertFalse(out.alertPosted, "the app shows it instead (E12)")
        assertNoSnapshot()
    }

    @Test fun `reboot mid-shift - restart prompt (boot count or monotonic clock), recording interrupted wins`() {
        val c = controller()
        startIdle(c)
        val out = recover(boot = BOOT + 1)
        assertTrue(out.rebooted)
        assertEquals(listOf(RecoveryAlert.RESTART to (null as Long?)), posted)

        posted.clear()
        val c2 = controller()
        startIdle(c2)
        assertTrue(recover(boot = 0, monoNow = 1_000).rebooted, "no boot count: the monotonic clock went back")
        assertEquals(listOf(RecoveryAlert.RESTART to (null as Long?)), posted)

        posted.clear()
        val c3 = controller()
        startIdle(c3)
        c3.recordNow(Trigger.APP_BUTTON)
        c3.play(2_000)
        recover(boot = BOOT + 1)
        assertEquals(RecoveryAlert.RECORDING_INTERRUPTED, posted.single().first)
    }

    @Test fun `app update mid-shift - restart prompt`() {
        val c = controller()
        startIdle(c)
        recover(ExitKind.UPDATED)
        assertEquals(listOf(RecoveryAlert.RESTART to (null as Long?)), posted)
    }

    @Test fun `recovery leaves a newer shift's snapshot alone`() {
        val c = controller()
        startIdle(c)
        val old = snapshots.load()!!
        snapshots.save(old.copy(shiftId = "01JF3Y0A1B2C3D4E5F6G7H8J9K", savedUtcMs = old.savedUtcMs + 1))
        StartupRecovery(snapshots, { emptyMap() }, SessionIndex.None, {}, { _, _ -> true }, { BOOT }, { clock.mono().value }, { true }).run(old, ExitKind.KILLED)
        assertNotNull(snapshots.load(), "a shift started meanwhile keeps its snapshot")
    }

    @Test fun `the heartbeat refreshes the snapshot and the shift row every 60 s`() {
        val c = controller(seconds = 200)
        val shift = startIdle(c)
        val first = snapshots.load()!!.heartbeatUtcMs
        c.play(61_000)
        val hb = snapshots.load()!!
        assertTrue(hb.heartbeatUtcMs > first)
        assertEquals(hb.heartbeatMonoNs, shiftRow(shift).lastHeartbeatMonoNs)
    }
}
