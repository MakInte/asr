package fieldvoice.capture.sdk

import org.junit.Test
import kotlin.test.assertEquals

class EventStreamGateTest {
    @Test fun `open while in the foreground or in a shift, and only once`() {
        val calls = mutableListOf<String>()
        val gate = EventStreamGate({ calls += "open" }, { calls += "close" })
        gate.foreground(true)
        gate.shift(true)
        gate.foreground(false) // the shift keeps it open with the screen off
        assertEquals(listOf("open"), calls)
        gate.shift(false)
        gate.shift(false)
        assertEquals(listOf("open", "close"), calls)
        gate.shift(true)
        assertEquals(listOf("open", "close", "open"), calls)
    }
}
