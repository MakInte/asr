package fieldvoice.capture.sdk.kws

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.VadTransition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * T3.1 on a device/emulator: the sherpa-onnx AAR loads the pilot KWS model and Silero VAD from
 * files, and the gated listener finds pilot phrases in replay clips. The models and clips are not
 * committed; the build copies them into this test APK's assets from `tools/fetch-models.sh` and
 * `tools/make-kws-fixtures.sh` output (capture-sdk/build.gradle.kts), and the test skips if they
 * are missing.
 */
@RunWith(AndroidJUnit4::class)
class SherpaOnDeviceTest {
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    /** Copies `assets/<dir>` to the target app's no-backup dir; returns the copy. */
    private fun unpack(dir: String): File {
        val out = File(target.noBackupFilesDir, "t31-assets/$dir")
        fun copy(path: String) {
            val children = testAssets.list(path).orEmpty()
            if (children.isEmpty()) {
                val f = File(target.noBackupFilesDir, "t31-assets/$path")
                f.parentFile!!.mkdirs()
                testAssets.open(path).use { i -> f.outputStream().use { i.copyTo(it) } }
            } else children.forEach { copy("$path/$it") }
        }
        copy(dir)
        return out
    }

    private fun readWav(f: File): ShortArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        b.position(12)
        while (b.remaining() >= 8) {
            val id = b.int; val len = b.int
            if (id == 0x61746164) return ShortArray(len / 2).also { b.asShortBuffer().get(it) }
            b.position(b.position() + len + (len and 1))
        }
        error("${f.name}: no data chunk")
    }

    @Test fun enginesLoadAndSpotPilotPhrases() {
        assumeTrue("models not in the test APK: run apps/android/tools/fetch-models.sh, then rebuild", testAssets.list("models/kws").orEmpty().isNotEmpty())
        assumeTrue("clips not in the test APK: run apps/android/tools/make-kws-fixtures.sh, then rebuild", testAssets.list("clips").orEmpty().isNotEmpty())
        val models = unpack("models")
        val clipFiles = unpack("clips").listFiles()!!.sortedBy { it.name }

        val loadStart = SystemClock.elapsedRealtime()
        val engine = SherpaAndroidBackend.engine(File(models, "kws/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"))
        engine.prepare(PilotKeywordSets.ALL)
        val vad = SherpaAndroidVad.detector(models)
        val spotter = GatedSpotter(engine, vad)
        val loadMs = SystemClock.elapsedRealtime() - loadStart

        // Each clip: 1.5 s of a ±30 LSB floor, the clip, 1.5 s of floor; one continuous epoch per set.
        val rnd = java.util.Random(31)
        val bySet = clipFiles.groupBy { f ->
            val id = f.name.substringBefore("__")
            PilotKeywordSets.ALL.first { s -> s.keywords.any { it.id == id } }.name
        }
        var frames = 0L
        var cpuMs = 0L
        var speechStarts = 0
        var expected = 0
        val found = HashMap<String, Int>()
        bySet.forEach { (set, files) ->
            val pad = ShortArray(24_000)
            val pcm = files.flatMap { pad.asList() + readWav(it).asList() } + pad.asList()
            val audio = ShortArray(pcm.size) { (pcm[it] + rnd.nextGaussian() * 30).roundToInt().coerceIn(-32_768, 32_767).toShort() }
            spotter.reset(FramePos(0))
            spotter.activate(set, FramePos(0), epoch = 0)
            val t = SystemClock.currentThreadTimeMillis()
            var f = 0
            while (f < audio.size) {
                val n = minOf(640, audio.size - f)
                spotter.accept(audio, f, n, FramePos(f.toLong())).forEach { e ->
                    when (e) {
                        is ListenEvent.Keyword -> found.merge(e.detection.keyword.id, 1, Int::plus)
                        is ListenEvent.Vad -> if (e.transition is VadTransition.SpeechStart) speechStarts++
                    }
                }
                f += n
            }
            cpuMs += SystemClock.currentThreadTimeMillis() - t
            frames += audio.size
            expected += files.size
        }
        // Pure noise: no speech, no keyword, and the spotter is never fed.
        val fedBefore = spotter.spotterFrames
        val noise = ShortArray(10 * KWS_SAMPLE_RATE) { (rnd.nextGaussian() * 1_000).roundToInt().toShort() }
        spotter.reset(FramePos(0)); spotter.activate("idle", FramePos(0), 0)
        var noiseEvents = 0
        var f = 0
        while (f < noise.size) { noiseEvents += spotter.accept(noise, f, 640, FramePos(f.toLong())).size; f += 640 }
        val noiseFed = spotter.spotterFrames - fedBefore
        spotter.close()

        val audioS = frames / KWS_SAMPLE_RATE.toDouble()
        println("$TAG: load ${loadMs} ms; ${"%.1f".format(audioS)} s of audio in $cpuMs ms CPU (RTF ${"%.3f".format(cpuMs / 1000.0 / audioS)}); " +
            "${expected} clips, $speechStarts speech starts, detections $found; noise events $noiseEvents, noise frames fed $noiseFed")
        assertTrue("VAD found speech in most clips ($speechStarts of $expected)", speechStarts >= expected * 3 / 4)
        assertTrue("the spotter found pilot phrases: $found", found.values.sum() >= expected / 3)
        assertTrue("found only phrases of the clips: $found", found.keys.all { id -> clipFiles.any { it.name.startsWith("${id}__") } })
        assertEquals("noise is not speech", 0, noiseEvents)
        assertEquals("the gate kept the spotter off during noise", 0L, noiseFed)
        assertTrue("faster than real time on one thread (RTF ${cpuMs / 1000.0 / audioS})", cpuMs / 1000.0 < audioS)
    }

    private companion object { const val TAG = "SherpaOnDeviceTest" }
}
