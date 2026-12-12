package fieldvoice.capture.sdk.feedback

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.capture.sdk.CaptureNotifications
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.ShiftCtx
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.Trigger
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * T3.4 on a device: earcons reach the platform as sonification playback (and only while the service is in
 * the foreground and no call holds the audio mode); speech goes out as navigation guidance; the recording
 * notification passes the platform's own Live Update check (F10).
 */
@RunWith(AndroidJUnit4::class)
class FeedbackOnDeviceTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val logged = Collections.synchronizedList(mutableListOf<Pair<String, Map<String, Any?>>>())
    private var foreground = true
    private val feedback = AndroidFeedback(ctx, foreground = { foreground }, verbose = { true }, log = { n, f -> logged += n to f; println("$TAG: $n $f") })

    @After fun tearDown() {
        audio.mode = AudioManager.MODE_NORMAL
        feedback.shutdown(5_000)
    }

    @Test fun everyEarconPlaysAsSonification() {
        for (k in EarconKind.entries) {
            val seen = watch(Earcons.spec(k).lengthMs + 600L) { feedback.cue(Effect.Earcon(k)) }
            assertTrue("$k: playback seen $seen, log $logged", AudioAttributes.USAGE_ASSISTANCE_SONIFICATION in seen)
        }
        assertTrue("$logged", logged.none { it.first == "feedback_failed" || it.first == "feedback_dropped" })
    }

    @Test fun nothingAudibleOutsideTheForegroundOrInACall() {
        foreground = false
        var seen = watch(900) { feedback.cue(Effect.Earcon(EarconKind.WAKE)) }
        assertFalse("played without the FGS: $seen", AudioAttributes.USAGE_ASSISTANCE_SONIFICATION in seen)
        assertEquals("not_foreground", logged.last().second["reason"])

        foreground = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        seen = watch(900) { feedback.cue(Effect.Earcon(EarconKind.WAKE)) }
        assertFalse("played during a call: $seen", AudioAttributes.USAGE_ASSISTANCE_SONIFICATION in seen)
        assertEquals("in_call", logged.last().second["reason"])
    }

    @Test fun speechGoesOutAsNavigationGuidance() {
        val seen = watch(6_000, until = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE) { feedback.cue(Effect.Speak("listening_on")) }
        assumeTrue("no TTS engine on this image: $logged", logged.none { it.second["reason"] == "tts_unavailable" })
        assertTrue("speech playback seen $seen, log $logged", AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE in seen)
    }

    @Test fun theRecordingNotificationIsPromotable() {
        assumeTrue(Build.VERSION.SDK_INT >= 36)
        val n = CaptureNotifications(ctx).also { it.ensureChannel() }
        val shift = ShiftCtx(ShiftId("01JF3Y0A1B2C3D4E5F6G7H8J9K"), MonoNanos(1))
        val rec = CaptureState.Recording(
            SessionId("01JF3Y0A1B2C3D4E5F6G7H8J9M"), Trigger.WAKE_WORD, FramePos(0), 250, MonoNanos(1), MonoNanos(1), 300_000,
        )
        val recording = n.build(CaptureModel(rec, shift = shift), System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos())
        val idle = n.build(CaptureModel(CaptureState.Idle(MonoNanos(1)), shift = shift), System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos())
        assertTrue("recording notification is not promotable", recording.hasPromotableCharacteristics())
        assertFalse(idle.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
        println("$TAG: canPostPromotedNotifications=${ctx.getSystemService(NotificationManager::class.java).canPostPromotedNotifications()}")
    }

    /** Runs [action], then collects the usages of active playback for [ms] (or until [until] shows up). */
    private fun watch(ms: Long, until: Int? = null, action: () -> Unit): Set<Int> {
        val seen = HashSet<Int>()
        action()
        val end = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < end) {
            audio.activePlaybackConfigurations.forEach { seen += it.audioAttributes.usage }
            if (until != null && until in seen) break
            SystemClock.sleep(10)
        }
        feedback.awaitIdle(10_000)
        return seen
    }

    private companion object {
        const val TAG = "FeedbackOnDeviceTest"
    }
}
