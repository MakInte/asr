package fieldvoice.capture.sdk.bench

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.telemetry.Telemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The 08 §9.4 probes on a real Android (T1.10): `/proc` per-thread CPU time is readable for our own
 * threads, the battery and power services answer. On an emulator the battery values are simulated.
 */
@RunWith(AndroidJUnit4::class)
class BenchProbesDeviceTest {
    @Test
    fun probesReadThreadsBatteryAndAudio() {
        val probes = AndroidBenchProbes(ApplicationProvider.getApplicationContext()) { AudioProgress(3, 16_000) }
        // A named thread that burns some CPU shows up under its own key.
        val t = Thread({
            val end = System.nanoTime() + 500_000_000
            var x = 0L
            while (System.nanoTime() < end) x += x xor System.nanoTime()
        }, "fv-bench-probe")
        t.start()
        Thread.sleep(150)
        val threads = probes.threads()
        val attrs = BenchSampler(probes, Telemetry.NONE).sample(BenchSampler.Reason.START)
        t.join()
        assertTrue(threads.toString(), threads.any { it.name == "fv-bench-probe" && it.cpuMs > 0 })
        assertTrue((probes.processCpuMs() ?: 0) > 0)
        val b = probes.battery()
        assertNotNull(b.levelPct)
        assertNotNull(probes.screenOn())
        assertEquals(AudioProgress(3, 16_000), probes.audio())
        assertTrue(attrs.keys.toString(), "cpu_ms_fv_bench_probe" in attrs)
    }
}
