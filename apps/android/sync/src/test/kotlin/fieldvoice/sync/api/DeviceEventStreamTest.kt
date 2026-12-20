package fieldvoice.sync.api

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class DeviceEventStreamTest {
    private lateinit var server: MockWebServer
    private lateinit var read: ReadClient

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        read = ReadClient(server.url("/api/v1/"), OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build()) { "read-token" }
    }

    @After fun tearDown() = server.close()

    private fun stream(body: String, code: Int = 200, type: String = "text/event-stream") = server.enqueue(
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", type).build(),
    )

    @Test fun `streams events with the read token and Last-Event-ID`() {
        stream("retry: 5000\n\nevent: ready\ndata: {\"t\":\"ready\"}\n\nid: 8\ndata: {\"t\":\"sync\",\"type\":\"report\"}\n\n")
        val seen = mutableListOf<SseEvent>()
        val r = read.streamDeviceEvents("7") { seen += it; true }
        assertEquals(StreamClosed(stopped = false, retryMs = 5000), (r as ApiResult.Ok).value)
        assertEquals(listOf("ready", "message"), seen.map { it.type })
        assertEquals("8", seen.last().id)
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/events/device", req.url.encodedPath)
        assertEquals("Bearer read-token", req.headers["Authorization"])
        assertEquals("7", req.headers["Last-Event-ID"])
        assertEquals("text/event-stream", req.headers["Accept"])
    }

    @Test fun `no Last-Event-ID on a fresh stream, and the handler can stop it`() {
        stream("event: ready\ndata: {}\n\nevent: end\ndata: {}\n\ndata: never\n\n")
        val seen = mutableListOf<String>()
        val r = read.streamDeviceEvents(null) { seen += it.type; it.type != "end" }
        assertEquals(true, (r as ApiResult.Ok).value.stopped)
        assertEquals(listOf("ready", "end"), seen)
        assertNull(server.takeRequest(5, TimeUnit.SECONDS)!!.headers["Last-Event-ID"])
    }

    @Test fun `a body that is not an event stream is a bad response, and errors decode`() {
        stream("<html>captive portal</html>", type = "text/html")
        assertIs<ApiFailure.BadResponse>(read.streamDeviceEvents(null) { true })
        stream("", code = 401)
        assertIs<ApiFailure.AuthRequired>(read.streamDeviceEvents(null) { true })
    }

    @Test fun `the stream outlives the base client's read timeout`() {
        // The base client gives up after 2 s; the stream's own client waits for heartbeats 30 s apart.
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .body("data: late\n\n").headersDelay(0, TimeUnit.SECONDS).bodyDelay(3, TimeUnit.SECONDS).build(),
        )
        val seen = mutableListOf<String>()
        assertIs<ApiResult.Ok<StreamClosed>>(read.streamDeviceEvents(null) { seen += it.data; true })
        assertEquals(listOf("late"), seen)
    }
}
