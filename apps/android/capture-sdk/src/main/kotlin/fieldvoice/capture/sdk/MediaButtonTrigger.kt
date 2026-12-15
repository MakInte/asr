package fieldvoice.capture.sdk

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import fieldvoice.capture.sdk.trigger.DoublePressDetector
import fieldvoice.capture.sdk.trigger.EntryPoint
import fieldvoice.capture.sdk.trigger.TriggerCommand

/**
 * Headset media-button trigger (08 §8.1 notes, 03 §3.6), created by the capture service **only** when
 * `CaptureSdkConfig.mediaButtonTrigger` is on (off by default, 10 §3 T3). A platform `MediaSession`
 * held for the shift; best effort, because Android routes buttons to the most recently active playback
 * session. No `MediaSessionService` and no fake "playing" state.
 *
 * A double press of play/pause or the headset hook toggles recording through [CaptureSdk.handle], so
 * [fieldvoice.capture.sdk.trigger.TriggerPolicy] checks the headset route and that a shift is running,
 * and the reducer logs a `button{media_button}` event. It never starts or stops a shift.
 */
internal class MediaButtonTrigger(private val context: Context) {
    private val detector = DoublePressDetector()
    private var session: MediaSession? = null

    fun start() {
        if (session != null) return
        session = MediaSession(context, "fieldvoice-shift").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val key = keyEvent(mediaButtonIntent) ?: return false
                    if (key.keyCode !in KEYS) return false
                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0 && detector.onPress(key.eventTime)) {
                        CaptureSdk.handle(EntryPoint.MEDIA_BUTTON, TriggerCommand.TOGGLE_RECORDING, headsetActive = headsetActive())
                    }
                    return true
                }
            })
            setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY_PAUSE).setState(PlaybackState.STATE_NONE, 0, 0f).build())
            isActive = true
        }
    }

    fun stop() {
        session?.run {
            isActive = false
            release()
        }
        session = null
    }

    private fun headsetActive(): Boolean {
        val am = context.getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADSET_TYPES }
    }

    private fun keyEvent(i: Intent): KeyEvent? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_KEY_EVENT)

    private companion object {
        val KEYS = setOf(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        val HEADSET_TYPES = buildSet {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }
}
