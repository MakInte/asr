package fieldvoice.capture.sdk.bench

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import fieldvoice.capture.sdk.kws.KwsDecodeCounter
import fieldvoice.core.telemetry.Telemetry
import java.io.File
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 08 §9.4 reads on a phone: `BatteryManager` (charge counter, current now/average), the sticky
 * `ACTION_BATTERY_CHANGED` (level, plugged, temperature), per-thread CPU time from
 * `/proc/self/task/<tid>/stat`, screen and Doze state, the audio ring head and the KWS decode count.
 */
internal class AndroidBenchProbes(
    private val context: Context,
    private val audioProgress: () -> AudioProgress?,
) : BenchProbes {
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val ticksPerSecond = Os.sysconf(OsConstants._SC_CLK_TCK)

    override fun elapsedMs(): Long = SystemClock.elapsedRealtime()

    override fun battery(): BatteryReading {
        // A null receiver only reads the sticky broadcast; nothing is registered.
        val sticky: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return BatteryReading(
            chargeCounterUah = property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            currentNowUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            currentAverageUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            levelPct = if (level >= 0 && scale > 0) level * 100 / scale else null,
            plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 },
            temperatureDeciC = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE },
        )
    }

    /** `Long.MIN_VALUE` (or 0 on some devices for current average) means unsupported. */
    private fun property(id: Int): Long? = battery?.getLongProperty(id)?.takeIf { it != Long.MIN_VALUE }

    override fun processCpuMs(): Long? =
        runCatching { ProcStat.parse(File("/proc/self/stat").readText())?.second }.getOrNull()?.let { ProcStat.ticksToMs(it, ticksPerSecond) }

    override fun threads(): List<ThreadCpu> =
        File("/proc/self/task").listFiles().orEmpty().mapNotNull { task ->
            // A thread can end between the listing and the read.
            runCatching { ProcStat.parse(File(task, "stat").readText()) }.getOrNull()
                ?.let { (comm, ticks) -> ThreadCpu(comm, ProcStat.ticksToMs(ticks, ticksPerSecond)) }
        }

    override fun screenOn(): Boolean? = power?.isInteractive

    override fun deviceIdle(): Boolean? = power?.isDeviceIdleMode

    override fun audio(): AudioProgress? = runCatching { audioProgress() }.getOrNull()

    override fun kwsDecodes(): Long = KwsDecodeCounter.value
}

/**
 * Runs a [BenchSampler] on its own thread (`fv-bench`) for the life of the capture service: a sample at
 * start, every [BenchConfig.intervalMs], and at stop. The thread holds no wake lock: if the CPU sleeps
 * through a period the sample comes late, and `interval_ms` shows it.
 */
internal class BenchRunner(private val sampler: BenchSampler, private val config: BenchConfig, private val telemetry: Telemetry) {
    private val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "fv-bench").also { it.isDaemon = true } }

    fun start() {
        executor.execute { guarded(BenchSampler.Reason.START) }
        executor.scheduleWithFixedDelay({ guarded(BenchSampler.Reason.PERIODIC) }, config.intervalMs, config.intervalMs, TimeUnit.MILLISECONDS)
    }

    /** A last sample, then the thread ends (waits ≤ 2 s). */
    fun stop() {
        try {
            executor.execute { guarded(BenchSampler.Reason.STOP) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            return
        }
        executor.shutdown()
        executor.awaitTermination(2, TimeUnit.SECONDS)
    }

    private fun guarded(reason: BenchSampler.Reason) {
        try {
            sampler.sample(reason)
        } catch (t: Exception) {
            telemetry.error("bench_sample_failed", t)
        }
    }

    companion object {
        fun forService(context: Context, config: BenchConfig, telemetry: Telemetry, audio: () -> AudioProgress?): BenchRunner =
            BenchRunner(BenchSampler(AndroidBenchProbes(context, audio), telemetry), config, telemetry)
    }
}
