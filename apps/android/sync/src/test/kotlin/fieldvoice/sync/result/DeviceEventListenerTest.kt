package fieldvoice.sync.result

import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.result.DeviceEventListener.Step
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceEventListenerTest {
    private lateinit var server: MockWebServer
    private lateinit var read: ReadClient
    private val calls = CopyOnWriteArrayList<String>()
    private val sink = object : DeviceEventSink {
        override fun resync() { calls += "resync" }
        override fun changed(type: String, high: Boolean) { calls += "$type${if (high) "!" else ""}" }
    }
    private lateinit var listener: DeviceEventListener

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        read = ReadClient(server.url("/api/v1/"), OkHttpClient()) { "read-token" }
        listener = DeviceEventListener({ read }, sink, sleep = {}, random = Random(1))
    }

    @After fun tearDown() {
        listener.stop()
        server.close()
    }

    private fun stream(body: String) = server.enqueue(
        MockResponse.Builder().code(200).body(body).addHeader("Content-Type", "text/event-stream").build(),
    )

    private fun status(code: Int, vararg headers: Pair<String, String>) = server.enqueue(
        MockResponse.Builder().code(code).apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build(),
    )

    private fun lastEventIdSent() = server.takeRequest(5, TimeUnit.SECONDS)!!.headers["Last-Event-ID"]

    @Test fun `a fresh stream fetches everything, then each event, and keeps its position`() {
        stream(
            "retry: 5000\n\nid: 40\nevent: ready\ndata: {\"t\":\"ready\"}\n\n: hb\n\n" +
                "id: 41\ndata: {\"t\":\"sync\",\"type\":\"session_result\",\"high\":true}\n\n" +
                "id: 42\ndata: {\"t\":\"sync\",\"type\":\"hazard_flag\"}\n\n" +
                "id: 43\ndata: not json\n\n",
        )
        // The body ended without `end`: the server went away; back off from its retry, counting from one.
        assertEquals(Step.Backoff(5000, reset = true), listener.connectOnce())
        assertEquals(listOf("resync", "session_result!", "hazard_flag"), calls)
        assertEquals("43", listener.lastEventId)
        assertNull(lastEventIdSent())
    }

    @Test fun `a resumed stream fetches nothing until events come, and a reset fetches everything`() {
        stream("id: 7\ndata: {\"t\":\"sync\",\"type\":\"report\"}\n\nevent: end\ndata: {\"t\":\"end\",\"reason\":\"token_expired\"}\n\n")
        assertEquals(Step.Now, listener.connectOnce())
        stream("event: ready\ndata: {\"t\":\"ready\"}\n\nevent: end\ndata: {\"t\":\"end\",\"reason\":\"token_expired\"}\n\n")
        // token_expired: reconnect at once, from where it was.
        assertEquals(Step.Now, listener.connectOnce())
        stream("id: 90\nevent: reset\ndata: {\"t\":\"reset\"}\n\n")
        listener.connectOnce()
        assertEquals(listOf("report", "resync"), calls)
        assertEquals("90", listener.lastEventId)
        assertNull(lastEventIdSent())
        assertEquals("7", lastEventIdSent())
        assertEquals("7", lastEventIdSent())
    }

    @Test fun `a revoked device's end frame hands its wipe order over, and the stream stops`() {
        val orders = CopyOnWriteArrayList<fieldvoice.sync.trust.WipeOrder>()
        val l = DeviceEventListener({ read }, sink, sleep = {}, random = Random(1), onWipe = { orders += it })
        stream("event: end\ndata: {\"t\":\"end\",\"reason\":\"device_revoked\",\"wipe\":\"a.b.c\",\"endorsements\":[\"e.f.g\"]}\n\n")
        assertEquals(Step.Stop, l.connectOnce())
        assertEquals(listOf(fieldvoice.sync.trust.WipeOrder("a.b.c", listOf("e.f.g"))), orders)
        // Only a revocation's end frame counts: a wipe member on any other end is ignored.
        stream("event: end\ndata: {\"t\":\"end\",\"reason\":\"token_expired\",\"wipe\":\"a.b.c\"}\n\n")
        assertEquals(Step.Now, l.connectOnce())
        assertEquals(1, orders.size)
    }

    @Test fun `stops for a revoked device, no credential, or a refused stream`() {
        stream("event: ready\ndata: {}\n\nevent: end\ndata: {\"t\":\"end\",\"reason\":\"device_revoked\"}\n\n")
        assertEquals(Step.Stop, listener.connectOnce())
        status(401)
        assertEquals(Step.Stop, listener.connectOnce())
        status(403)
        assertEquals(Step.Stop, listener.connectOnce())
        assertEquals(Step.Stop, DeviceEventListener({ null }, sink).connectOnce())
    }

    @Test fun `an id the server never sent is dropped, and server errors back off from Retry-After`() {
        stream("id: 5\ndata: {\"t\":\"sync\",\"type\":\"report\"}\n\n")
        listener.connectOnce()
        status(400)
        assertEquals(Step.Now, listener.connectOnce())
        assertNull(listener.lastEventId)
        status(503, "Retry-After" to "30")
        assertEquals(Step.Backoff(30_000), listener.connectOnce())
        server.enqueue(MockResponse.Builder().code(200).body("<html/>").addHeader("Content-Type", "text/html").build())
        assertEquals(Step.Backoff(DeviceEventListener.DEFAULT_RETRY_MS), listener.connectOnce())
    }

    @Test fun `backoff grows with failures, keeps the floor, and stops at five minutes`() {
        val l = DeviceEventListener({ read }, sink, random = Random(7))
        val first = l.backoffMs(1, 0)
        assertTrue(first in 1_000..2_000, "$first")
        assertTrue(l.backoffMs(4, 0) in 8_000..16_000)
        assertEquals(5_000, l.backoffMs(1, 5_000))
        repeat(20) { assertTrue(l.backoffMs(40, 0) in 150_000..300_000) }
        assertEquals(DeviceEventListener.MAX_BACKOFF_MS, l.backoffMs(1, 3_600_000))
    }

    @Test fun `start keeps one stream open until stop, which ends it at once`() {
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .body("id: 1\nevent: ready\ndata: {}\n\n").bodyDelay(30, TimeUnit.SECONDS).build(),
        )
        val live = DeviceEventListener({ read }, sink)
        live.start()
        live.start()
        server.takeRequest(5, TimeUnit.SECONDS)!!
        live.stop()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (Thread.getAllStackTraces().keys.any { it.name == "fv-device-events" && it.isAlive } && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(Thread.getAllStackTraces().keys.none { it.name == "fv-device-events" && it.isAlive })
        assertEquals(1, server.requestCount)
    }
}
