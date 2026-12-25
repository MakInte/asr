package fieldvoice.core.audio.android

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import fieldvoice.core.audio.AudioSignal
import fieldvoice.core.audio.CaptureConfig
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.session.EpochReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Emulator/device smoke test for the real recorder (T1.3). Not run in CI (no device); compiled by
 * `:core-audio:compileDebugAndroidTestKotlin`. Run with `./gradlew :core-audio:connectedDebugAndroidTest`.
 *
 * Checks: the recorder opens at 16 kHz, frames reach the ring at about real time, anchors arrive on
 * the BOOTTIME clock near `elapsedRealtimeNanos`, and a restart is a new epoch from frame 0.
 */
@RunWith(AndroidJUnit4::class)
class AndroidAudioCaptureSmokeTest {
    @get:Rule val mic: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Test fun capturesAnchorsAndRestarts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clock = AndroidMonoClock(context)
        val signals = CopyOnWriteArrayList<AudioSignal>()
        val cap = AndroidAudioCapture(context, clock, onSignal = { signals += it })
        val e0 = cap.start(CaptureConfig(anchorPeriodMs = 1_000), EpochReason.SHIFT_START)
        val cursor = cap.ring.openAnalysisCursor("smoke", FramePos(0))
        try {
            Thread.sleep(3_000)
            val frames = cap.ring.writePos().value
            assertTrue("expected ~3 s of audio, got $frames frames", frames in 2L * PcmRing.SAMPLE_RATE..4L * PcmRing.SAMPLE_RATE)
            assertTrue(cursor.available() > 0)

            cap.restart(EpochReason.MANUAL)
            Thread.sleep(500)
            assertEquals(e0.index + 1, cap.epoch.value!!.index)
        } finally {
            cap.stop()
        }
        val now = clock.mono()
        val anchors = signals.filterIsInstance<AudioSignal.Anchor>()
        assertTrue("expected anchors, got $signals", anchors.size >= 3)
        assertEquals(listOf(e0.index, e0.index + 1), signals.filterIsInstance<AudioSignal.EpochStarted>().map { it.epoch })
        anchors.forEach { a ->
            assertTrue("anchor on BOOTTIME", now.value - a.at.value in 0..60_000_000_000L)
        }
    }
}
