package fieldvoice.capture.sdk.bench

import fieldvoice.core.telemetry.DefaultRedactor
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.core.telemetry.TelemetryFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchSamplerTest {
    private class FakeProbes : BenchProbes {
        var elapsed = 1_000L
        var charge: Long? = 4_000_000
        var kws = 0L
        var audio: AudioProgress? = AudioProgress(0, 0)
        var threads = listOf(ThreadCpu("fv-capture-stat", 100), ThreadCpu("fv-audio-captur", 50), ThreadCpu("RenderThread", 7))
        override fun elapsedMs() = elapsed
        override fun battery() = BatteryReading(charge, -120_000, null, 87, 0, 312)
        override fun processCpuMs() = 900L
        override fun threads() = threads
        override fun screenOn() = false
        override fun deviceIdle() = false
        override fun audio() = audio
        override fun kwsDecodes() = kws
    }

    private class Recorder : Telemetry {
        val lines = mutableListOf<String>()
        override fun event(name: String, attrs: Map<String, Any?>) {
            lines += TelemetryFormat.line(name, attrs, DefaultRedactor)
        }
        override fun error(name: String, t: Throwable?, attrs: Map<String, Any?>) = error("unexpected $name")
    }

    @Test
    fun `first sample has no deltas, later ones cover the interval`() {
        val p = FakeProbes()
        val log = Recorder()
        val s = BenchSampler(p, log)
        val first = s.sample(BenchSampler.Reason.START)
        assertEquals(0, first["seq"])
        assertEquals("start", first["reason"])
        assertNull(first["interval_ms"])
        assertNull(first["kws_decodes_delta"])
        assertNull(first[BenchSampler.AUDIO_READ_PERMILLE])

        // 5 min later: reads never stopped (16 kHz × 300 s) and the KWS decoded 7 500 chunks.
        p.elapsed += 300_000
        p.kws = 7_500
        p.audio = AudioProgress(0, 16_000L * 300)
        p.charge = 3_990_000
        val second = s.sample(BenchSampler.Reason.PERIODIC)
        assertEquals(1, second["seq"])
        assertEquals(300_000L, second["interval_ms"])
        assertEquals(7_500L, second["kws_decodes_delta"])
        assertEquals(16_000L * 300, second["audio_frames_delta"])
        assertEquals(1000L, second[BenchSampler.AUDIO_READ_PERMILLE])
        assertEquals(3_990_000L, second["charge_uah"])
        assertEquals(100L, second["cpu_ms_fv_capture_stat"])
        assertEquals(50L, second["cpu_ms_fv_audio_captur"])
        assertEquals(7L, second["cpu_ms_other"])

        // Every attribute is a valid Telemetry key and nothing is scrubbed away: numbers only.
        assertEquals(2, log.lines.size)
        log.lines.forEach { line ->
            assertTrue(line, line.startsWith("bench_sample "))
            assertFalse(line, "invalid_" in line)
            assertFalse(line, "<" in line)
        }
        assertTrue(log.lines[1], " charge_uah=3990000 " in log.lines[1])
    }

    @Test
    fun `reads that stalled with the screen off show as a low read ratio`() {
        val p = FakeProbes()
        val s = BenchSampler(p, Telemetry.NONE)
        s.sample(BenchSampler.Reason.START)
        p.elapsed += 300_000
        p.audio = AudioProgress(0, 16_000L * 30) // only 30 s of audio in 5 min
        assertEquals(100L, s.sample(BenchSampler.Reason.PERIODIC)[BenchSampler.AUDIO_READ_PERMILLE])
    }

    @Test
    fun `a new audio epoch counts its own frames only, and no capture gives no ratio`() {
        assertEquals(500L, BenchSampler.audioFramesSince(AudioProgress(0, 9_000), AudioProgress(1, 500)))
        assertEquals(0L, BenchSampler.audioFramesSince(AudioProgress(2, 9_000), AudioProgress(2, 8_000)))
        assertNull(BenchSampler.audioFramesSince(null, AudioProgress(0, 1)))
        assertNull(BenchSampler.audioFramesSince(AudioProgress(0, 1), null))
    }

    @Test
    fun `thread keys are valid telemetry keys, pools are summed, the rest is other`() {
        val attrs = BenchSampler.threadAttrs(
            listOf(ThreadCpu("fv-sdk-io", 3), ThreadCpu("fv-sdk-io", 4), ThreadCpu("binder:123_2", 10), ThreadCpu("fv-Weird Name!", 1)),
        )
        assertEquals(mapOf("cpu_ms_fv_sdk_io" to 7L, "cpu_ms_fv_weird_name" to 1L, "cpu_ms_other" to 10L), attrs)
        val many = (0 until 40).map { ThreadCpu("fv-t$it", 1) }
        val bounded = BenchSampler.threadAttrs(many)
        assertEquals(BenchSampler.MAX_NAMED_THREADS + 1, bounded.size)
        assertEquals(40L - BenchSampler.MAX_NAMED_THREADS, bounded["cpu_ms_other"])
        assertTrue(Regex("[a-z][a-z0-9_]{0,31}").matches(BenchSampler.threadKey("fv-a-very-long-thread-name-that-goes-on")))
    }

    @Test
    fun `proc stat lines parse even with spaces and parens in comm`() {
        val line = "4321 (fv-capture (x) y) S 1 4321 0 0 -1 4194624 100 0 0 0 250 75 0 0 20 0 1 0 12345 0 0"
        assertEquals("fv-capture (x) y" to 325L, ProcStat.parse(line))
        assertNull(ProcStat.parse("garbage"))
        assertEquals(3250L, ProcStat.ticksToMs(325, 100))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an interval below a second is refused`() {
        BenchConfig(intervalMs = 10)
    }

    @Test
    fun `the default interval is the 08 section 9_4 five minutes`() {
        assertEquals(300_000L, BenchConfig().intervalMs)
    }
}
