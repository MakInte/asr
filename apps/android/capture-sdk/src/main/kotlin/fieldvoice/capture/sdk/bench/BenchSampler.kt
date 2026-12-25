package fieldvoice.capture.sdk.bench

import fieldvoice.core.telemetry.Telemetry

/**
 * Bench builds only (T1.10, 08 §9.4): the in-app battery sampler. Off (null) in debug and release.
 * [intervalMs] is 5 min by default, the 08 §9.4 cadence.
 */
data class BenchConfig(val intervalMs: Long = DEFAULT_INTERVAL_MS) {
    init {
        require(intervalMs >= MIN_INTERVAL_MS) { "bench interval below ${MIN_INTERVAL_MS} ms: $intervalMs" }
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 5 * 60_000L
        const val MIN_INTERVAL_MS = 1_000L
    }
}

/** One `BatteryManager` read. Null = the property is not supported on this device. */
data class BatteryReading(
    /** `BATTERY_PROPERTY_CHARGE_COUNTER`, µAh. */
    val chargeCounterUah: Long?,
    /** `BATTERY_PROPERTY_CURRENT_NOW`, µA (sign convention differs by OEM). */
    val currentNowUa: Long?,
    /** `BATTERY_PROPERTY_CURRENT_AVERAGE`, µA; many devices don't report it. */
    val currentAverageUa: Long?,
    val levelPct: Int?,
    /** `EXTRA_PLUGGED`: 0 = on battery. A plugged phone's numbers are not a battery run. */
    val plugged: Int?,
    val temperatureDeciC: Int?,
)

/** CPU time of one thread so far ([name] is the kernel `comm`, ≤ 15 chars). */
data class ThreadCpu(val name: String, val cpuMs: Long)

/** The audio ring's write head: whether reads kept going (screen off, Doze), 08 §9.4. */
data class AudioProgress(val epoch: Int, val framesInEpoch: Long)

/** Where the sampler reads from; the Android implementation is [AndroidBenchProbes]. */
interface BenchProbes {
    fun elapsedMs(): Long
    fun battery(): BatteryReading
    fun processCpuMs(): Long?
    fun threads(): List<ThreadCpu>
    fun screenOn(): Boolean?
    fun deviceIdle(): Boolean?
    /** Null when no capture is running. */
    fun audio(): AudioProgress?
    fun kwsDecodes(): Long
}

/**
 * Turns [BenchProbes] reads into one `bench_sample` [Telemetry] event (T2.10: no `android.util.Log`,
 * numbers only, no free text). Values are cumulative where they are counters (CPU ms, KWS decodes) so a
 * lost line costs nothing; `*_delta` and [AUDIO_READ_PERMILLE] cover the interval since the last sample.
 * `tools/battery/report.py` turns the lines into a report. Not thread-safe: one caller ([BenchRunner]).
 */
class BenchSampler(
    private val probes: BenchProbes,
    private val telemetry: Telemetry,
    private val sampleRate: Int = 16_000,
) {
    private var seq = 0
    private var lastElapsedMs: Long? = null
    private var lastKws: Long? = null
    private var lastAudio: AudioProgress? = null

    /** Takes one sample, logs it and returns its attributes. [reason]: `start`, `periodic` or `stop`. */
    fun sample(reason: Reason): Map<String, Any?> {
        val now = probes.elapsedMs()
        val interval = lastElapsedMs?.let { now - it }
        val b = probes.battery()
        val kws = probes.kwsDecodes()
        val audio = probes.audio()
        val attrs = LinkedHashMap<String, Any?>()
        attrs["seq"] = seq++
        attrs["reason"] = reason.wire
        attrs["elapsed_ms"] = now
        attrs["interval_ms"] = interval
        attrs["charge_uah"] = b.chargeCounterUah
        attrs["current_ua"] = b.currentNowUa
        attrs["current_avg_ua"] = b.currentAverageUa
        attrs["level_pct"] = b.levelPct
        attrs["plugged"] = b.plugged
        attrs["temp_dc"] = b.temperatureDeciC
        attrs["screen_on"] = probes.screenOn()
        attrs["idle_mode"] = probes.deviceIdle()
        attrs["kws_decodes"] = kws
        attrs["kws_decodes_delta"] = lastKws?.let { kws - it }
        attrs["audio_epoch"] = audio?.epoch
        val frames = audioFramesSince(lastAudio, audio)
        attrs["audio_frames_delta"] = frames
        attrs[AUDIO_READ_PERMILLE] = if (frames != null && interval != null && interval > 0) frames * 1000L * 1000L / (interval * sampleRate) else null
        attrs["cpu_ms_process"] = probes.processCpuMs()
        attrs.putAll(threadAttrs(probes.threads()))
        lastElapsedMs = now
        lastKws = kws
        lastAudio = audio
        telemetry.event(EVENT, attrs)
        return attrs
    }

    enum class Reason(val wire: String) { START("start"), PERIODIC("periodic"), STOP("stop") }

    companion object {
        const val EVENT = "bench_sample"
        /** Frames read in the interval per 1000 frames of wall time: ~1000 = reads never stopped. */
        const val AUDIO_READ_PERMILLE = "audio_read_permille"
        /** At most this many named threads; the rest go to `cpu_ms_other` (bounded line length). */
        const val MAX_NAMED_THREADS = 16

        /**
         * Frames written since [before]. Within one epoch, the head's advance; after a restart (new
         * epoch, the ring counts from 0 again), the new epoch's frames only. Null without capture.
         */
        fun audioFramesSince(before: AudioProgress?, now: AudioProgress?): Long? = when {
            now == null || before == null -> null
            now.epoch == before.epoch -> (now.framesInEpoch - before.framesInEpoch).coerceAtLeast(0)
            else -> now.framesInEpoch
        }

        /**
         * `cpu_ms_<thread>` for our own threads (`fv-*`, summed by name: a pool's threads share one),
         * `cpu_ms_other` for everything else (ART, binder, onnxruntime...), all cumulative ms.
         */
        fun threadAttrs(threads: List<ThreadCpu>): Map<String, Long> {
            val ours = LinkedHashMap<String, Long>()
            var other = 0L
            for (t in threads) {
                if (t.name.startsWith("fv-")) {
                    val key = threadKey(t.name)
                    if (key in ours || ours.size < MAX_NAMED_THREADS) {
                        ours[key] = (ours[key] ?: 0L) + t.cpuMs
                        continue
                    }
                }
                other += t.cpuMs
            }
            return ours.toSortedMap() + ("cpu_ms_other" to other)
        }

        /** A Telemetry key (`[a-z][a-z0-9_]{0,31}`) for a thread name. */
        fun threadKey(name: String): String =
            ("cpu_ms_" + name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')).take(32)
    }
}

/** Parses `/proc/<pid>/task/<tid>/stat` (and `/proc/self/stat`) lines: proc(5). */
object ProcStat {
    /** `comm` and utime + stime in clock ticks, or null for a line that doesn't parse. */
    fun parse(line: String): Pair<String, Long>? {
        val open = line.indexOf('(')
        val close = line.lastIndexOf(')')
        if (open < 0 || close < open) return null
        val comm = line.substring(open + 1, close)
        // After ")": field 3 (state) is index 0, so utime (14) and stime (15) are 11 and 12.
        val rest = line.substring(close + 1).trim().split(' ')
        val utime = rest.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = rest.getOrNull(12)?.toLongOrNull() ?: return null
        return comm to (utime + stime)
    }

    fun ticksToMs(ticks: Long, ticksPerSecond: Long): Long = if (ticksPerSecond <= 0) 0 else ticks * 1000 / ticksPerSecond
}
