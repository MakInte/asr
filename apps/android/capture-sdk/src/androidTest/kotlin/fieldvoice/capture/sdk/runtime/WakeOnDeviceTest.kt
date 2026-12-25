package fieldvoice.capture.sdk.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.capture.sdk.kws.Listening
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.PrivacyDefaults
import fieldvoice.storage.SealResult
import fieldvoice.storage.SessionFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * T3.2 on a device/emulator, with the real engines: "clean wake + report" (08 §9.2). Each pilot voice
 * says "okay field voice", talks, says "stop recording", then goes quiet; the audio plays through
 * `FixtureAudioCapture` into the real ring, [Listening]'s sherpa-onnx KWS + Silero VAD, the controller
 * and the sealer. Every wake must start within ±150 ms of the phrase onset (13 T3.2) and keep it.
 * T3.3 adds "continue" 1.5 s after the stop (the same Session reopens and the second end closes it),
 * and "stop recording" run straight into more speech, which must not stop the report.
 *
 * The models and clips come from the test APK's assets (capture-sdk/build.gradle.kts); the test skips
 * without them. T3.1 found 1 of 3 of these wake clips on the emulator, so it needs at least one wake,
 * not three.
 */
@RunWith(AndroidJUnit4::class)
class WakeOnDeviceTest {
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(target.noBackupFilesDir, "t32").also { it.deleteRecursively(); it.mkdirs() }

    private fun unpack(dir: String): File {
        fun copy(path: String) {
            val children = assets.list(path).orEmpty()
            if (children.isEmpty()) {
                val f = File(root, "assets/$path")
                f.parentFile!!.mkdirs()
                assets.open(path).use { i -> f.outputStream().use { i.copyTo(it) } }
            } else children.forEach { copy("$path/$it") }
        }
        copy(dir)
        return File(root, "assets/$dir")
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

    /** First sample above ±300, as the host replay measures onsets (the clips are clean TTS). */
    private fun onset(c: ShortArray) = c.indexOfFirst { abs(it.toInt()) > 300 }.coerceAtLeast(0)
    private fun offset(c: ShortArray) = c.indexOfLast { abs(it.toInt()) > 300 }.let { if (it < 0) c.size else it + 1 }

    /** [wakeLatencyMs]: phrase end → Recording, in audio time: KWS decode + the 250 ms heartbeat (08 §4.7 rows 3–4). */
    private class Result(
        val voice: String, val startErrMs: Long?, val keptOnset: Boolean?, val end: EndReason?, val wakeLatencyMs: Long? = null,
        val sessions: Int = 0, val continued: Boolean = false, val ends: Int = 0, val rejected: Int = 0,
    )

    @Test fun cleanWakeAndReportStartsWithin150msOfTheOnset() {
        assumeTrue("models not in the test APK: run apps/android/tools/fetch-models.sh, then rebuild", assets.list("models/kws").orEmpty().isNotEmpty())
        assumeTrue("clips not in the test APK: run apps/android/tools/make-kws-fixtures.sh, then rebuild", assets.list("clips").orEmpty().isNotEmpty())
        val models = unpack("models")
        assertTrue(Listening.available(models))
        val clips = unpack("clips")

        val results = listOf("samantha", "eddy", "reed").map { voice ->
            val wake = readWav(File(clips, "start.okay_field_voice__$voice.wav"))
            val report = readWav(File(clips, "later.ask_me_later__$voice.wav")) // speech that is no keyword while recording
            val end = readWav(File(clips, "end.stop_recording__$voice.wav"))
            run(voice, models, wake, report, end)
        }
        val summary = results.joinToString("; ") { "${it.voice}: start ${it.startErrMs} ms, wake latency ${it.wakeLatencyMs} ms, onset kept ${it.keptOnset}, end ${it.end}" }
        println("$TAG: $summary")

        val woke = results.filter { it.startErrMs != null }
        assertTrue("at least one wake: $summary", woke.isNotEmpty())
        woke.forEach {
            assertTrue("${it.voice}: start error ${it.startErrMs} ms not within ±150 ms ($summary)", it.startErrMs!! in -150..150)
            assertEquals("${it.voice}: the phrase onset is kept", true, it.keptOnset)
        }
    }

    @Test fun continueAfterTheEndPhraseReopensTheSameSession() {
        assumeTrue("models not in the test APK: run apps/android/tools/fetch-models.sh, then rebuild", assets.list("models/kws").orEmpty().isNotEmpty())
        assumeTrue("clips not in the test APK: run apps/android/tools/make-kws-fixtures.sh, then rebuild", assets.list("clips").orEmpty().isNotEmpty())
        val models = unpack("models")
        val clips = unpack("clips")
        val results = listOf("samantha", "eddy", "reed").map { voice ->
            fun clip(id: String) = readWav(File(clips, "${id}__$voice.wav"))
            val end = clip("end.stop_recording")
            run(voice, models, clip("start.okay_field_voice"), clip("later.ask_me_later"), end,
                then = listOf(ShortArray(1_500 * 16), clip("continue.continue"), ShortArray(500 * 16), clip("later.ask_me_later"), ShortArray(500 * 16), end))
        }
        val summary = results.joinToString("; ") { "${it.voice}: woke ${it.startErrMs != null}, sessions ${it.sessions}, continued ${it.continued}, ends ${it.ends}, end ${it.end}" }
        println("$TAG: $summary")
        val woke = results.filter { it.startErrMs != null }
        assertTrue("at least one wake: $summary", woke.isNotEmpty())
        woke.forEach { assertEquals("${it.voice}: one Session ($summary)", 1, it.sessions) }
        // The spotter's recall on these clips isn't 100 % (T3.1): one reopened report is the bar here.
        val reopened = woke.filter { it.continued }
        assertTrue("at least one \"continue\" reopened its report: $summary", reopened.isNotEmpty())
        reopened.forEach {
            assertEquals("${it.voice}: the second end closed it ($summary)", EndReason.END_PHRASE, it.end)
            assertEquals("${it.voice}: two ends logged ($summary)", 2, it.ends)
        }
    }

    @Test fun stopRecordingSaidMidSentenceDoesNotStopTheReport() {
        assumeTrue("models not in the test APK: run apps/android/tools/fetch-models.sh, then rebuild", assets.list("models/kws").orEmpty().isNotEmpty())
        assumeTrue("clips not in the test APK: run apps/android/tools/make-kws-fixtures.sh, then rebuild", assets.list("clips").orEmpty().isNotEmpty())
        val models = unpack("models")
        val clips = unpack("clips")
        val results = listOf("samantha", "eddy", "reed").map { voice ->
            fun clip(id: String) = readWav(File(clips, "${id}__$voice.wav"))
            fun voiced(c: ShortArray) = c.copyOfRange(onset(c), offset(c))
            val end = clip("end.stop_recording")
            val later = clip("later.ask_me_later")
            // "…stop recording ask me later ask me later…": the speech runs on with no pause, then a real end.
            val midSentence = voiced(end) + voiced(later) + voiced(later)
            run(voice, models, clip("start.okay_field_voice"), later, midSentence,
                then = listOf(ShortArray(1_000 * 16), later, ShortArray(500 * 16), end))
        }
        val summary = results.joinToString("; ") { "${it.voice}: woke ${it.startErrMs != null}, sessions ${it.sessions}, rejected ${it.rejected}, ends ${it.ends}, end ${it.end}" }
        println("$TAG: $summary")
        val woke = results.filter { it.startErrMs != null }
        assertTrue("at least one wake: $summary", woke.isNotEmpty())
        woke.forEach {
            assertEquals("${it.voice}: one Session, not cut at the mid-sentence phrase ($summary)", 1, it.sessions)
            assertEquals("${it.voice}: one end, the real one ($summary)", 1, it.ends)
            assertEquals("${it.voice}: ($summary)", EndReason.END_PHRASE, it.end)
        }
    }

    /**
     * 2 s floor | wake | 0.5 s | report | 0.5 s | end | [then] | 8 s floor (0.7 s to close, the 3 s
     * continue window and its 1.5 s grace), with a ±30 LSB noise floor throughout.
     */
    private fun run(
        voice: String, models: File, wake: ShortArray, report: ShortArray, end: ShortArray, then: List<ShortArray> = emptyList(),
    ): Result {
        val gap = { ms: Int -> ShortArray(ms * 16) }
        val parts = listOf(gap(2_000), wake, gap(500), report, gap(500), end) + then + listOf(gap(8_000))
        val wakeOnset = 2_000L * 16 + onset(wake)
        val wakeEnd = 2_000L * 16 + offset(wake)
        val rnd = java.util.Random(32)
        val audio = parts.flatMap { it.asList() }.let { pcm ->
            ShortArray(pcm.size) { (pcm[it] + rnd.nextGaussian() * 30).roundToInt().coerceIn(-32_768, 32_767).toShort() }
        }

        val clock = VirtualClock(monoNs = 9_000_000_000_000, boot = 1)
        val fixture = FixtureAudioCapture(clock, audio)
        val store = SessionFileStore(File(root, voice), PlaintextFileCipher)
        val sealed = HashMap<SessionId, SealResult>()
        var drained = 0
        val c = CaptureController(
            capture = fixture,
            signals = SignalSource { fixture.signalLog.let { l -> l.subList(drained, l.size).toList().also { drained = l.size } } },
            clock = clock,
            reducer = CaptureReducer(CaptureParams(vad = true), UlidGenerator(clock, Random(5))),
            store = store, cipher = PlaintextFileCipher, trail = NoTrail, host = NoHost,
            identity = CaptureIdentity(
                tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
                app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
                device = SessionManifest.Device(CaptureIdentity.UNENROLLED_DEVICE, "Google", "emulator", 37, 4096),
                userId = CaptureIdentity.UNENROLLED_USER,
                privacy = PrivacyDefaults.placeholder(),
                locale = "en-US",
                engines = Listening.engines,
            ),
            flacBackend = { JvmFlacEncoder() }, zoneId = { "America/Denver" },
            onSealed = { id, r -> sealed[id] = r },
            listener = Listening.create(models),
        )
        try {
            c.startShift(Trigger.APP_BUTTON)
            var recording: CaptureState.Recording? = null
            var recordingAtFrame = 0L
            // 250 ms of audio per heartbeat, as the service ticks.
            repeat(audio.size / 4_000) { i ->
                fixture.runFor(250)
                c.tick()
                if (recording == null) {
                    recording = c.model.value.state as? CaptureState.Recording
                    recordingAtFrame = (i + 1) * 4_000L
                }
            }
            val rec = recording ?: return Result(voice, null, null, null)
            val m = (sealed[rec.session] as? SealResult.Sealed)?.manifest
            val keepFrom = rec.startFrame.value - rec.preRollMs * 16L
            val events = if (m != null) store.readEvents(rec.session).map { it.body } else emptyList()
            return Result(
                voice,
                startErrMs = (rec.startFrame.value - wakeOnset) / 16,
                keptOnset = (m?.audio?.chunks?.first()?.startFrame ?: keepFrom) <= wakeOnset,
                end = m?.end?.reason,
                wakeLatencyMs = (recordingAtFrame - wakeEnd) / 16,
                sessions = sealed.size,
                continued = events.any { it is EventBody.Continue },
                ends = events.count { it is EventBody.End },
                rejected = events.count { it is EventBody.EndRejected },
            )
        } finally {
            c.close()
        }
    }

    private object NoTrail : TrailControl {
        override val trail = LocationTrail()
        override val permission = "none"
        override fun start(mode: LocationMode) = true
        override fun setMode(mode: LocationMode) {}
        override fun stop() {}
    }

    private object NoHost : CaptureHost {
        override fun publish(model: CaptureModel) {}
        override fun wakeLock(on: Boolean, timeoutMs: Long) {}
        override fun stopService() {}
    }

    private companion object { const val TAG = "WakeOnDeviceTest" }
}
