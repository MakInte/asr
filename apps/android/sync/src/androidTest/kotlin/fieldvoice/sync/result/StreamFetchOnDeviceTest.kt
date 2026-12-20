package fieldvoice.sync.result

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.ShiftEntity
import fieldvoice.storage.db.ShiftStatus
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * Plan 0.4 on a device: the appliance's event stream in place of FCM, on the real JobScheduler. A
 * `{"t":"sync","type":"session_result","high":true}` event on `GET /events/device` → an expedited
 * `FetchResultWorker` → `GET /result` against MockWebServer (a contract fixture) → Room, and the
 * content-free notifier.
 */
@RunWith(AndroidJUnit4::class)
class StreamFetchOnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = File(context.cacheDir, "stream-fetch-test.db")
    private lateinit var db: FieldVoiceDatabase
    private lateinit var repo: SessionRepository
    private lateinit var server: MockWebServer
    private val notified = CopyOnWriteArrayList<Int>()
    private val sid = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"
    private lateinit var client: ReadClient
    private var listener: DeviceEventListener? = null

    @Before fun setUp() = runBlocking {
        dbFile.delete()
        db = FieldVoiceDatabase.open(context, FrameworkSQLiteOpenHelperFactory(), dbFile)
        repo = SessionRepository(db)
        val shift = "01JF3Y0A1B2C3D4E5F6G7H8J9K"
        db.shifts().upsert(
            ShiftEntity(
                id = shift, toolId = "fieldcrew", userId = "u", deviceId = "d", startedUtcMs = 1_800_000_000_000,
                startedMonoNs = 1, bootCount = 1, tz = "America/New_York", status = ShiftStatus.ENDED,
                lastHeartbeatUtcMs = 1_800_000_000_000, lastHeartbeatMonoNs = 1,
            ),
        )
        db.sessions().insert(
            SessionEntity(
                id = sid, shiftId = shift, toolId = "fieldcrew", purpose = SessionPurpose.REPORT, trigger = Trigger.APP_BUTTON,
                status = SessionStatus.UPLOADED, statusChangedUtcMs = 1_800_000_000_000, createdUtcMs = 1_800_000_000_000,
                createdMonoNs = 1, bootCount = 1, epochStart = 1, startFrame = 0, urgentHint = false, micRoute = "builtin",
                dirPath = "sessions/$sid",
            ),
        )
        server = MockWebServer().apply { start() }
        val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        client = ReadClient(server.url("/api/v1/"), http, { "read-token" })
        val wm = WorkManager.getInstance(context)
        val scheduler = ResultFetchScheduler({ wm }, repo)
        val fetcher = ResultFetcher(repo, { client })
        ResultWorkers.graph = { ResultWorkers.Graph(fetcher, scheduler, { notified += it }) }
    }

    @After fun tearDown() {
        listener?.stop()
        ResultWorkers.graph = null
        WorkManager.getInstance(context).cancelUniqueWork(ResultFetchScheduler.uniqueName(sid)).result.get()
        server.close()
        db.close()
        dbFile.delete()
    }

    private fun fixture(name: String): String {
        val root = FieldVoiceJson.parseToJsonElement(
            context.assets.open("review-bundle/$name.json").use { it.readBytes().decodeToString() },
        ) as JsonObject
        val session = JsonObject((root["session"] as JsonObject) + ("id" to JsonPrimitive(sid)))
        val reports = (root["reports"] as JsonArray).map { JsonObject((it as JsonObject) + ("id" to JsonPrimitive("rpt_stream_device"))) }
        return JsonObject(root + ("session" to session) + ("reports" to JsonArray(reports))).toString()
    }

    @Test fun aHighResultEventFetchesTheResultIntoRoom() {
        val stream = "event: ready\ndata: {\"t\":\"ready\"}\n\nid: 12\ndata: {\"t\":\"sync\",\"type\":\"session_result\",\"high\":true}\n\n"
        var streams = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                // One stream with the event; reconnects after it ends are refused, so the listener backs off.
                "/api/v1/events/device" -> if (streams++ == 0) {
                    MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream").body(stream).build()
                } else {
                    MockResponse.Builder().code(503).build()
                }
                "/api/v1/sessions/$sid/result" ->
                    MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(fixture("hazard-pin")).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
        listener = DeviceEventListener({ client }, ResultEventSink({ ResultWorkers.graph?.invoke()?.scheduler })).also { it.start() }

        val wm = WorkManager.getInstance(context)
        val end = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2)
        fun infos() = wm.getWorkInfosForUniqueWork(ResultFetchScheduler.uniqueName(sid)).get()
        while (System.currentTimeMillis() < end && infos().none { it.state == WorkInfo.State.SUCCEEDED }) Thread.sleep(250)
        assertEquals(WorkInfo.State.SUCCEEDED, infos().single().state)

        assertEquals("/api/v1/events/device", server.takeRequest(5, TimeUnit.SECONDS)!!.url.encodedPath)
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/sessions/$sid/result", request.url.encodedPath)
        assertEquals("Bearer read-token", request.headers["Authorization"])
        val (row, report) = runBlocking { repo.get(sid)!! to repo.report("rpt_stream_device")!! }
        assertEquals(SessionStatus.RESULT_READY, row.status)
        assertEquals("rpt_stream_device", row.reportId)
        assertEquals(ReportStatus.NEEDS_REVIEW, report.status)
        assertEquals(listOf(1), notified)
    }
}
