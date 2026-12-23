package fieldvoice.capture.sdk.feedback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.capture.sdk.state.Effect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/**
 * Rscribe T7.9 on a device: every spoken path works in airplane mode. The system path needs the image's TTS engine
 * to have an offline English voice (the emulator's Google TTS does); the bundled path needs the voice staged in
 * `/data/local/tmp/fieldvoice-tts` (`tools/push-models.sh --stage-tts`). Either skips when its voice is missing.
 * Logs the bundled voice's load time, first-audio wait and real-time factor (`OfflineVoiceOnDevice:`): on an
 * emulator that is the host's CPU, so the phone number is [HW].
 */
@RunWith(AndroidJUnit4::class)
class OfflineVoiceOnDeviceTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val logged = Collections.synchronizedList(mutableListOf<Pair<String, Map<String, Any?>>>())
    private val log: (String, Map<String, Any?>) -> Unit = { n, f -> logged += n to f; println("$TAG: $n $f") }
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val staged = File("/data/local/tmp/fieldvoice-tts")
    private var wasAirplane = false

    @Before fun airplaneOn() {
        wasAirplane = airplane()
        shell("cmd connectivity airplane-mode enable")
        val end = SystemClock.uptimeMillis() + 10_000
        while (!airplane() && SystemClock.uptimeMillis() < end) SystemClock.sleep(100)
        assertTrue("airplane mode did not turn on", airplane())
    }

    @After fun airplaneBack() {
        if (!wasAirplane) shell("cmd connectivity airplane-mode disable")
    }

    @Test fun anOfflineSystemVoiceSpeaksInAirplaneMode() {
        val voice = VoiceChooser.choose(ctx, null, attrs, log)
        assumeTrue("no offline system voice on this image: $logged", voice != null)
        try {
            assertEquals(VoiceSource.SYSTEM, voice!!.source)
            val words = mutableListOf<Int>()
            val outcome = voice.say("Recording. Say stop when you're done.", "t79-system", 0, 15_000, { false }) { words += it }
            assertEquals("log $logged", LineVoice.Outcome.DONE, outcome)
        } finally {
            voice?.release()
        }
    }

    @Test fun theBundledVoiceSpeaksInAirplaneMode() {
        assumeTrue("bundled voice not staged: run apps/android/tools/push-models.sh --stage-tts", BundledVoice.available(staged))
        val voice = BundledLineVoice(BundledVoice.files(staged), attrs, log)
        try {
            val loadStart = SystemClock.elapsedRealtime()
            assertTrue("load failed: $logged", voice.load())
            val loadMs = SystemClock.elapsedRealtime() - loadStart
            val line = "Report sent. Crossarm cracked on pole 4417, about 300 feet north of the substation. " +
                "Crew 12 is 15 minutes out, so stay clear of the line."
            val usages = HashSet<Int>()
            val words = mutableListOf<Int>()
            val t0 = SystemClock.elapsedRealtime()
            val outcome = voice.say(line, "t79-bundled", 0, 60_000, {
                audio.activePlaybackConfigurations.forEach { usages += it.audioAttributes.usage }
                false
            }) { words += it }
            val sayMs = SystemClock.elapsedRealtime() - t0
            assertEquals("log $logged", LineVoice.Outcome.DONE, outcome)
            assertTrue("played as $usages", AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE in usages)
            assertTrue("word progress went backwards: $words", words.zipWithNext().all { (a, b) -> b >= a })
            val first = logged.first { it.first == "tts_bundled_first_audio" }.second["synth_ms"]
            println("$TAG: load_ms=$loadMs first_audio_ms=$first say_ms=$sayMs words=${words.size}")
        } finally {
            voice.release()
        }
    }

    @Test fun theBundledVoiceStopsMidLine() {
        assumeTrue("bundled voice not staged: run apps/android/tools/push-models.sh --stage-tts", BundledVoice.available(staged))
        val voice = BundledLineVoice(BundledVoice.files(staged), attrs, log)
        try {
            assertTrue(voice.load())
            val t0 = SystemClock.elapsedRealtime()
            val outcome = voice.say(
                "This line is long enough that it is still playing when the worker starts talking, which cuts it off.",
                "t79-cut", 0, 60_000, { SystemClock.elapsedRealtime() - t0 > 1_500 },
            ) {}
            assertEquals(LineVoice.Outcome.STOPPED, outcome)
            assertTrue("took ${SystemClock.elapsedRealtime() - t0} ms to stop", SystemClock.elapsedRealtime() - t0 < 4_000)
        } finally {
            voice.release()
        }
    }

    @Test fun theFeedbackSaysItsLinesInAirplaneMode() {
        val feedback = AndroidFeedback(ctx, foreground = { true }, verbose = { true }, models = staged, log = log)
        try {
            val seen = HashSet<Int>()
            feedback.cue(Effect.Speak("listening_on"))
            val end = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < end && AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE !in seen) {
                audio.activePlaybackConfigurations.forEach { seen += it.audioAttributes.usage }
                SystemClock.sleep(10)
            }
            feedback.awaitIdle(20_000)
            val voice = logged.lastOrNull { it.first == "tts_voice" }?.second?.get("source")
            assumeTrue("no voice of either kind here: $logged", voice != null && voice != "none")
            assertTrue("speech playback seen $seen, log $logged", AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE in seen)
            assertTrue("$logged", logged.none { it.first == "feedback_failed" || it.first == "feedback_dropped" })
        } finally {
            feedback.shutdown(5_000)
        }
    }

    private fun airplane() = Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1

    private fun shell(cmd: String) {
        val pfd: ParcelFileDescriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private companion object {
        const val TAG = "OfflineVoiceOnDevice"
    }
}
