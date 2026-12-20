package fieldvoice.sync.api

import okio.Buffer
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SseReaderTest {
    private fun reader(text: String) = SseReader(Buffer().writeUtf8(text))

    @Test fun `reads the frames the appliance sends`() {
        val r = reader(
            "retry: 5000\n\n" +
                "id: 41\nevent: ready\ndata: {\"t\":\"ready\"}\n\n" +
                ": hb\n\n" +
                "id: 42\ndata: {\"t\":\"sync\",\"type\":\"session_result\",\"high\":true}\n\n" +
                "event: end\ndata: {\"t\":\"end\",\"reason\":\"token_expired\"}\n\n",
        )
        assertEquals(SseEvent("ready", "{\"t\":\"ready\"}", "41"), r.next())
        assertEquals(5000L, r.retryMs)
        assertEquals(SseEvent("message", "{\"t\":\"sync\",\"type\":\"session_result\",\"high\":true}", "42"), r.next())
        // An event without its own id carries the last one (the spec's last event ID buffer).
        assertEquals(SseEvent("end", "{\"t\":\"end\",\"reason\":\"token_expired\"}", "42"), r.next())
        assertNull(r.next())
        assertEquals("42", r.lastEventId)
    }

    @Test fun `joins data lines, takes values without the one leading space, and accepts CRLF`() {
        val r = reader("data:a\r\ndata:  b\r\nevent:x\r\n\r\n")
        assertEquals(SseEvent("x", "a\n b", null), r.next())
    }

    @Test fun `drops a message the body cut off, and ignores unknown fields and bad retry`() {
        val r = reader("foo: bar\nretry: 5s\ndata: whole\n\ndata: cut")
        assertEquals("whole", r.next()!!.data)
        assertNull(r.next())
        assertNull(r.retryMs)
    }

    @Test fun `a blank line without data dispatches nothing and forgets the event name`() {
        val r = reader("event: ready\n\ndata: x\n\n")
        assertEquals(SseEvent("message", "x", null), r.next())
    }
}
