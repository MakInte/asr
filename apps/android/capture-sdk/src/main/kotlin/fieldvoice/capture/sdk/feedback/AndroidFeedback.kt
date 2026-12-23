package fieldvoice.capture.sdk.feedback

import android.content.Context
import android.hardware.SensorPrivacyManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import fieldvoice.capture.sdk.R
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.HapticPattern
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Plays the reducer's Earcon, Speak and Haptic effects (08 §1.2 FeedbackPlayer, 04 §1.2), one at a
 * time on its own thread (`fv-feedback`) so the capture thread never waits on audio.
 *
 * - [FeedbackGate] decides first: audio only while [foreground] (F5), nothing audible in a call,
 *   quiet mode drops verbose speech, earcons over SCO start after 300 ms of silence.
 * - Audio focus `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` around each cue (08 §6.1): earcons as
 *   `USAGE_ASSISTANCE_SONIFICATION`, speech as `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`. Denied focus
 *   (a call took it, another app holds it exclusively) drops the cue; the haptic and the notification
 *   still tell the worker.
 * - No wake-word threshold boost while a cue plays: earcons are tones, and no spoken line contains a
 *   keyword (`SpeechLinesTest`). Raising it rebuilds the spotter's streams, which would cut a "continue"
 *   said right after the stop earcon.
 * - Review lines (T4.4, [speakLine]) share the thread, so they follow the dialog's earcons in order.
 *   Each reports its word starts (`onRangeStart`, for the coordinator's echo guard) and its end;
 *   [stopLines] is barge-in: it cuts the line playing and drops the queued ones, from any thread.
 *
 * - Lines are said by an offline voice only (Rscribe T7.9, [VoiceChooser]): an offline system voice, else the
 *   bundled one, else none. With none, the line goes to [onScreen] instead (the earcons and haptics still play).
 *
 * Not done: the 04 §1.2 volume floor (raising a stream's volume is the user's call; a muted stream means
 * haptics only) and E3(d)'s "earcons muted when the output falls back to the loudspeaker".
 */
class AndroidFeedback(
    private val context: Context,
    private val foreground: () -> Boolean,
    private val verbose: () -> Boolean,
    /** Where the wake-word models live: the bundled voice is looked for under it (null: no bundled voice). */
    private val models: File? = null,
    /** A line no voice could say (T7.9): show it. Feedback thread. */
    private val onScreen: (String) -> Unit = {},
    /** The voice was chosen (T7.9). Feedback thread. */
    private val onVoice: (VoiceSource) -> Unit = {},
    private val log: (String, Map<String, Any?>) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "fv-feedback") }
    private val earconAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val speechAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val pcm = HashMap<Pair<EarconKind, Int>, ShortArray>()
    private var voice: LineVoice? = null
    /** When the voice was last chosen (elapsed ms); 0: never. A failed choice is retried after [VOICE_RETRY_MS]. */
    private var voiceChosenAt = 0L
    /** Bumped by [stopLines]: a review line queued before the bump is dropped unsaid. */
    private val lineGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var speaking: LineVoice? = null

    /** What happens to a review line (callbacks on the feedback or TTS thread: post them on). */
    interface LineListener {
        /** The word at [charOffset] of the line starts now (0 when the line starts). */
        fun progress(charOffset: Int)
        fun done()
        /** Not said: `not_foreground`, `in_call`, `focus_denied`, `tts_unavailable`, `tts_error`, `tts_timeout`. */
        fun failed(reason: String)
    }

    /** A review read-back line (T4.4): after the cues queued so far; see the class notes. Any thread. */
    fun speakLine(id: Long, text: String, listener: LineListener) {
        val gen = lineGeneration.get()
        try {
            executor.execute { playLine(gen, id, text, listener) }
        } catch (_: RejectedExecutionException) {
            listener.failed("shutting_down")
        }
    }

    /**
     * A message from the speech scheduler (Rscribe T7.8): [key] and [args] rendered like a reducer line,
     * said after the cues queued so far. Unlike a review line, barge-in ([stopLines]) doesn't drop it, and it
     * always ends in [LineListener.done] or [LineListener.failed] (`unknown_speech_key`, `stopped`, …).
     */
    fun sayMessage(id: Long, key: String, args: Map<String, String>, listener: LineListener) {
        try {
            executor.execute {
                val text = text(Cue.Say(key, args)) ?: return@execute listener.failed("unknown_speech_key")
                playLine(null, id, text, listener)
            }
        } catch (_: RejectedExecutionException) {
            listener.failed("shutting_down")
        }
    }

    /** Barge-in: cut the review line being said and drop the queued ones (no callback for them). Any thread. */
    fun stopLines() {
        lineGeneration.incrementAndGet()
        speaking?.stop()
    }

    /** Chooses the voice now (and loads the bundled one), so the first line isn't late. Any thread. */
    fun prepare() {
        try {
            executor.execute { voice() }
        } catch (_: RejectedExecutionException) {
            // shutting down
        }
    }

    /** Any thread. Effects other than Earcon / Speak / Haptic are ignored. */
    fun cue(effect: Effect) {
        try {
            executor.execute { play(effect) }
        } catch (_: RejectedExecutionException) {
            // shutting down
        }
    }

    /** Waits up to [timeoutMs] for the cues queued so far to finish (not on the feedback thread). */
    fun awaitIdle(timeoutMs: Long) {
        val f = try {
            executor.submit { }
        } catch (_: RejectedExecutionException) {
            return
        }
        try {
            f.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // timed out or interrupted: go on stopping
        }
    }

    /** Lets queued cues finish (the shift's "Listening off"), up to [awaitMs], then releases everything. */
    fun shutdown(awaitMs: Long) {
        executor.shutdown()
        if (!executor.awaitTermination(awaitMs, TimeUnit.MILLISECONDS)) executor.shutdownNow()
        voice?.release()
        voice = null
    }

    private fun play(effect: Effect) {
        val cue = FeedbackGate.decide(effect, FeedbackContext(foreground(), inCall(), verbose(), scoOutput(), speakerOutput()))
        try {
            when (cue) {
                is Cue.Sound -> withFocus(earconAttrs, cue) { sound(cue) }
                is Cue.Say -> withFocus(speechAttrs, cue) { say(cue) }
                is Cue.Buzz -> buzz(cue.pattern)
                is Cue.Drop -> if (cue.reason != "not_a_cue") log("feedback_dropped", mapOf("reason" to cue.reason, "cue" to effect.label()))
            }
        } catch (t: RuntimeException) {
            log("feedback_failed", mapOf("cue" to effect.label(), "error" to t.javaClass.simpleName))
        }
    }

    private fun withFocus(attrs: AudioAttributes, cue: Cue, block: () -> Unit) {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        if (audio.requestAudioFocus(req) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            log("feedback_dropped", mapOf("reason" to "focus_denied", "cue" to cue.toString()))
            return
        }
        try {
            block()
        } finally {
            audio.abandonAudioFocusRequest(req)
        }
    }

    private fun sound(c: Cue.Sound) {
        val samples = pcm.getOrPut(c.kind to c.leadSilenceMs) { Earcons.render(c.kind, leadSilenceMs = c.leadSilenceMs) }
        val track = AudioTrack.Builder()
            .setAudioAttributes(earconAttrs)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(Earcons.SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build()
        try {
            track.write(samples, 0, samples.size)
            track.play()
            Thread.sleep(samples.size * 1000L / Earcons.SAMPLE_RATE_HZ + TAIL_MS)
            track.stop()
        } finally {
            track.release()
        }
    }

    private fun say(c: Cue.Say) {
        val text = text(c) ?: run {
            log("feedback_dropped", mapOf("reason" to "unknown_speech_key", "cue" to c.key))
            return
        }
        val voice = voice() ?: run {
            onScreen(text)
            log("feedback_dropped", mapOf("reason" to "tts_unavailable", "cue" to c.key))
            return
        }
        voice.say(text, c.key, scoLeadMs = 0, timeoutMs = SPEECH_TIMEOUT_MS, cut = { false }) { }
    }

    /**
     * The voice (feedback thread): chosen on first use, and again after [VOICE_RETRY_MS] while there is none
     * (the system engine may have been slow to start, or a voice was installed since).
     */
    private fun voice(): LineVoice? {
        val now = android.os.SystemClock.elapsedRealtime()
        if (voice == null && (voiceChosenAt == 0L || now - voiceChosenAt >= VOICE_RETRY_MS)) {
            voiceChosenAt = now
            voice = VoiceChooser.choose(context, models, speechAttrs, log)
            val v = voice
            onVoice(v?.source ?: VoiceSource.NONE)
            log("tts_voice", mapOf("source" to (v?.source ?: VoiceSource.NONE).wire, "voice" to v?.name))
        }
        return voice
    }

    private fun text(c: Cue.Say): String? {
        val r = context.resources
        if (c.key == "mic_lost_saved") {
            val s = c.args["dur"]?.toLongOrNull() ?: 0
            val dur = if (s < 60) r.getQuantityString(R.plurals.fv_say_seconds, s.toInt(), s.toInt())
            else r.getQuantityString(R.plurals.fv_say_minutes, (s / 60).toInt(), (s / 60).toInt())
            return r.getString(R.string.fv_say_mic_lost_saved, dur)
        }
        if (c.key == "fault_ahead") return r.getString(R.string.fv_say_fault_ahead, c.args["line"].orEmpty())
        if (c.key == "crew_alert") return r.getString(R.string.fv_say_crew_alert, c.args["line"].orEmpty())
        if (c.key == "dispatch_message") {
            val from = c.args["from"]?.takeIf { it.isNotBlank() } ?: r.getString(R.string.fv_say_dispatch_sender_unknown)
            val body = c.args["text"].orEmpty().trim().let { if (it.isEmpty() || it.last() in ".?!") it else "$it." }
            val res = if (c.args["urgent"] == "true") R.string.fv_say_dispatch_message_urgent else R.string.fv_say_dispatch_message
            return r.getString(res, from, body)
        }
        if (c.key == "etr_reminder") return r.getString(R.string.fv_say_etr_reminder, c.args["line"].orEmpty())
        if (c.key == "briefing") return r.getString(R.string.fv_say_briefing, c.args["line"].orEmpty())
        if (c.key == fieldvoice.capture.sdk.speech.SpeechScheduler.VOICE_COMMAND) return r.getString(R.string.fv_say_voice_command, c.args["line"].orEmpty())
        if (c.key == "paused_for") {
            val min = (c.args["min"]?.toLongOrNull() ?: 0).toInt()
            return r.getString(R.string.fv_say_paused_for, r.getQuantityString(R.plurals.fv_say_minutes, min, min))
        }
        // 08 §2.5 E2: name the system toggle only where the phone has one (Android 12+).
        if (c.key == "mic_blocked" && micToggleExists()) return r.getString(R.string.fv_say_mic_blocked_toggle)
        return SPEECH[c.key]?.let(r::getString)
    }

    /** [gen]: the review generation the line belongs to; null for a scheduler message (never dropped by barge-in). */
    private fun playLine(gen: Long?, id: Long, text: String, l: LineListener) {
        if (gen != null && gen != lineGeneration.get()) return
        val ctx = FeedbackContext(foreground(), inCall(), verbose(), scoOutput(), speakerOutput())
        when {
            !ctx.foreground -> return l.failed("not_foreground")
            ctx.inCall -> return l.failed("in_call")
        }
        val voice = voice() ?: run {
            onScreen(text)
            return l.failed("tts_unavailable")
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttrs)
            .setOnAudioFocusChangeListener { }
            .build()
        if (audio.requestAudioFocus(req) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return l.failed("focus_denied")
        try {
            if (gen != null && gen != lineGeneration.get()) return
            speaking = voice
            val utterance = if (gen == null) "fv-message-$id" else "fv-review-$id"
            // 04 §1.2: an SCO link clips the first ~300 ms.
            val outcome = voice.say(
                text, utterance,
                scoLeadMs = if (ctx.scoOutput) FeedbackGate.SCO_LEAD_MS else 0,
                timeoutMs = LINE_BASE_MS + LINE_MS_PER_CHAR * text.length,
                cut = { gen != null && gen != lineGeneration.get() },
                progress = l::progress,
            )
            when (outcome) {
                LineVoice.Outcome.DONE -> l.done()
                LineVoice.Outcome.STOPPED -> if (gen == null) l.failed("stopped") // a review line: barge-in, the coordinator knows
                else -> l.failed(outcome.reason)
            }
        } finally {
            speaking = null
            audio.abandonAudioFocusRequest(req)
        }
    }

    private fun buzz(p: HapticPattern) {
        val v = vibrator?.takeIf { it.hasVibrator() } ?: return
        val effect = when (p) {
            HapticPattern.TICK -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            HapticPattern.ONE -> VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE)
            HapticPattern.ONE_FIRM -> VibrationEffect.createOneShot(120, 255)
            HapticPattern.TWO -> VibrationEffect.createWaveform(longArrayOf(0, 60, 120, 60), intArrayOf(0, 180, 0, 180), -1)
            HapticPattern.TWO_SHORT -> VibrationEffect.createWaveform(longArrayOf(0, 40, 80, 40), intArrayOf(0, 255, 0, 255), -1)
            HapticPattern.THREE -> VibrationEffect.createWaveform(longArrayOf(0, 80, 100, 80, 100, 80), intArrayOf(0, 255, 0, 255, 0, 255), -1)
        }
        v.vibrate(effect)
    }

    /** A call, VoIP call or ringing holds the audio mode (no READ_PHONE_STATE needed). */
    private fun inCall(): Boolean = when (audio.mode) {
        AudioManager.MODE_NORMAL -> false
        else -> true
    }

    /** Speech would play from the loudspeaker: routed there (33+), or no private output connected. */
    private fun speakerOutput(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            audio.getAudioDevicesForAttributes(speechAttrs).all { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        } else {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in PRIVATE_OUTPUTS }
        }

    private fun micToggleExists(): Boolean = Build.VERSION.SDK_INT >= 31 &&
        context.getSystemService(SensorPrivacyManager::class.java)?.supportsSensorToggle(SensorPrivacyManager.Sensors.MICROPHONE) == true

    private fun scoOutput(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        else @Suppress("DEPRECATION") audio.isBluetoothScoOn

    private fun Effect.label(): String = when (this) {
        is Effect.Earcon -> "earcon:${kind.name.lowercase()}"
        is Effect.Speak -> "speak:$key"
        is Effect.Haptic -> "haptic:${pattern.name.lowercase()}"
        else -> javaClass.simpleName
    }

    private companion object {
        val PRIVATE_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
        )
        const val TAIL_MS = 30L
        /** A phone with no voice tries again this long after (a slow engine start, a voice installed since). */
        const val VOICE_RETRY_MS = 5 * 60_000L
        const val SPEECH_TIMEOUT_MS = 8_000L
        /** A review line's backstop: 2 s plus 150 ms a character (a summary is ~12 chars/s). */
        const val LINE_BASE_MS = 2_000L
        const val LINE_MS_PER_CHAR = 150L

        val SPEECH = mapOf(
            "listening_on" to R.string.fv_say_listening_on,
            "listening_off" to R.string.fv_say_listening_off,
            "listening_resumed" to R.string.fv_say_listening_resumed,
            "still_recording" to R.string.fv_say_still_recording,
            "stopped_after_pause" to R.string.fv_say_stopped_after_pause,
            "saved" to R.string.fv_say_saved,
            "queued_offline" to R.string.fv_say_queued_offline,
            "save_failed" to R.string.fv_say_save_failed,
            "discarded_undo" to R.string.fv_say_discarded_undo,
            "route_failed_phone_mic" to R.string.fv_say_route_failed_phone_mic,
            "mic_in_use" to R.string.fv_say_mic_in_use,
            "mic_blocked" to R.string.fv_say_mic_blocked,
            "storage_full" to R.string.fv_say_storage_full,
            "battery_low_paused" to R.string.fv_say_battery_low_paused,
            "paused_until_resume" to R.string.fv_say_paused_until_resume,
            "paused" to R.string.fv_say_paused,
            "call_report_saved" to R.string.fv_say_call_report_saved,
            "call_report_not_saved" to R.string.fv_say_call_report_not_saved,
            "earbud_lost" to R.string.fv_say_earbud_lost,
            "urgent_marked" to R.string.fv_say_urgent_marked,
            "in_call" to R.string.fv_say_in_call,
            "battery_low" to R.string.fv_say_battery_low,
            "too_hot" to R.string.fv_say_too_hot,
            "mic_permission_missing" to R.string.fv_say_mic_permission_missing,
            "mic_fault" to R.string.fv_say_mic_fault,
        )
    }
}
