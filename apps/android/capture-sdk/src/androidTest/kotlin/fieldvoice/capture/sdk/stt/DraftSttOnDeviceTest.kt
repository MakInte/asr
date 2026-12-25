package fieldvoice.capture.sdk.stt

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.wakeword.api.WordErrorRate
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * T5.16 on a device/emulator: the sherpa-onnx AAR loads the draft STT model from files and transcribes
 * replay clips. Nothing here is committed: the clips come in this test APK's assets (capture-sdk/build.gradle.kts,
 * from `tools/make-kws-fixtures.sh`), the 137 MB model from `/data/local/tmp/fieldvoice-stt`
 * (`tools/push-models.sh --stage-stt`); the test skips if either is missing. Logs load time and real-time factor (System.out, `DraftSttOnDevice:`): on an
 * emulator that is the host's CPU, so the phone number is [HW].
 */
@RunWith(AndroidJUnit4::class)
class DraftSttOnDeviceTest {
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    private fun unpack(dir: String): File {
        val root = File(target.noBackupFilesDir, "t516-assets")
        fun copy(path: String) {
            val children = testAssets.list(path).orEmpty()
            if (children.isEmpty()) {
                val f = File(root, path)
                f.parentFile!!.mkdirs()
                testAssets.open(path).use { i -> f.outputStream().use { i.copyTo(it) } }
            } else children.forEach { copy("$path/$it") }
        }
        copy(dir)
        return File(root, dir)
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

    @Test fun pilotModelTranscribesReplayClips() {
        val models = File("/data/local/tmp/fieldvoice-stt")
        assumeTrue("STT model not staged: run apps/android/tools/push-models.sh --stage-stt", DraftStt.available(models))
        assumeTrue("clips not in the test APK: run apps/android/tools/make-kws-fixtures.sh, then rebuild", testAssets.list("stt-clips").orEmpty().isNotEmpty())
        val clips = unpack("stt-clips").listFiles()!!.sortedBy { it.name }
        val refs = String(testAssets.open("stt-clips-references.txt").readBytes()).lines().filter { it.isNotBlank() && !it.startsWith("#") }

        val loadStart = SystemClock.elapsedRealtime()
        val asr = DraftStt.create(models)
        val loadMs = SystemClock.elapsedRealtime() - loadStart
        var total = WordErrorRate.Counts.ZERO
        var audioMs = 0L; var computeMs = 0L
        asr.use {
            for (f in clips) {
                val ref = refs[f.name.substringBefore("__").toInt() - 1]
                val t = it.transcribe(readWav(f))
                val c = WordErrorRate.counts(ref, t.text)
                total += c
                audioMs += t.audioMs; computeMs += t.computeMs
                println("$TAG: ${f.name}: wer=${"%.3f".format(c.wer)} rtf=${"%.3f".format(t.rtf)} \"${t.text}\"")
                assertTrue("${f.name}: no words", t.words.isNotEmpty())
                assertTrue("${f.name}: word times outside the audio", t.words.all { w -> w.startMs in 0..t.audioMs && w.endMs in w.startMs..t.audioMs })
            }
        }
        val rtf = computeMs.toDouble() / audioMs
        println("$TAG: model=${asr.modelId} load_ms=$loadMs clips=${clips.size} audio_ms=$audioMs compute_ms=$computeMs rtf=${"%.3f".format(rtf)} wer=${"%.3f".format(total.wer)}")
        // The host eval measured 0.27 on all voices and 0.06 on samantha; these clips are the clearer voices.
        assertTrue("WER ${total.wer}", total.wer <= 0.30)
        assertTrue("slower than real time: RTF $rtf", rtf < 1.0)
    }

    private companion object { const val TAG = "DraftSttOnDevice" }
}
