package fieldvoice.capture.sdk.kws

import fieldvoice.wakeword.sherpa.KwsBackend
import fieldvoice.wakeword.sherpa.KwsHit
import fieldvoice.wakeword.sherpa.KwsStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CountingKwsBackendTest {
    private class FakeStream : KwsStream {
        var decodes = 0
        var resets = 0
        val hit = KwsHit("end_report", floatArrayOf(0.1f))
        override fun acceptWaveform(samples: FloatArray) = Unit
        override fun isReady() = decodes < 3
        override fun decode() { decodes++ }
        override fun keyword() = hit
        override fun reset() { resets++ }
        override fun close() = Unit
    }

    private class FakeBackend : KwsBackend {
        val streams = mutableListOf<FakeStream>()
        var closed = false
        override fun createStream(keywords: String) = FakeStream().also { streams += it }
        override fun close() { closed = true }
    }

    @Test
    fun `every decode is counted and everything else passes through`() {
        var counted = 0
        val inner = FakeBackend()
        val backend = inner.counted { counted++ }
        val a = backend.createStream("a")
        val b = backend.createStream("b")
        while (a.isReady()) a.decode()
        b.decode()
        a.reset()
        assertEquals(4, counted)
        assertEquals(listOf(3, 1), inner.streams.map { it.decodes })
        assertEquals(1, inner.streams[0].resets)
        assertSame(inner.streams[0].hit, a.keyword())
        backend.close()
        assertTrue(inner.closed)
    }

    @Test
    fun `the default hook feeds the process-wide counter the bench sampler reads`() {
        val before = KwsDecodeCounter.value
        val s = FakeBackend().counted().createStream("x")
        repeat(5) { s.decode() }
        assertEquals(before + 5, KwsDecodeCounter.value)
    }
}
