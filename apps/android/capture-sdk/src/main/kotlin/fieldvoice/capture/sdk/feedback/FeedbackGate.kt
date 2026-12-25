package fieldvoice.capture.sdk.feedback

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.HapticPattern

/**
 * What the phone knows at the moment a cue would play, beyond the reducer's model.
 *
 * @param foreground the capture service is in the foreground. Apps targeting 15+ may request audio
 *   focus only as the top app or from a running FGS (F5), so earcons and speech need it.
 * @param inCall the platform's audio mode says a call (or VoIP / ringing) is on. The reducer already
 *   drops cues while it knows of a call (invariant 4); this catches the gap before it hears of one.
 * @param verbose 04 §1.2 verbose mode (earcons plus short speech); quiet mode drops `verboseOnly` speech.
 * @param scoOutput the output goes over a Bluetooth SCO link, which clips the first ~300 ms.
 * @param speakerOutput cues would come out of the phone's loudspeaker (no earbud or headset), so
 *   `privateOnly` speech is dropped (08 §2.5 E3a).
 */
data class FeedbackContext(
    val foreground: Boolean,
    val inCall: Boolean,
    val verbose: Boolean,
    val scoOutput: Boolean,
    val speakerOutput: Boolean = false,
)

/** What to do with one Earcon / Speak / Haptic effect. */
sealed interface Cue {
    data class Sound(val kind: EarconKind, val leadSilenceMs: Int) : Cue
    data class Say(val key: String, val args: Map<String, String>) : Cue
    data class Buzz(val pattern: HapticPattern) : Cue
    data class Drop(val reason: String) : Cue
}

/** Pure: the platform rules between a reducer cue and the speaker (08 §6.1 channel rules, 04 §1.2). */
object FeedbackGate {
    /** 04 §1.2: silence before an earcon on a link that may just have opened. */
    const val SCO_LEAD_MS = 300

    fun decide(effect: Effect, ctx: FeedbackContext): Cue = when (effect) {
        // No audio focus needed; the reducer never sends one alone during a call.
        is Effect.Haptic -> Cue.Buzz(effect.pattern)
        is Effect.Earcon -> audible(ctx) ?: Cue.Sound(effect.kind, if (ctx.scoOutput) SCO_LEAD_MS else 0)
        is Effect.Speak -> audible(ctx) ?: when {
            effect.verboseOnly && !ctx.verbose -> Cue.Drop("quiet_mode")
            effect.privateOnly && ctx.speakerOutput -> Cue.Drop("not_private")
            else -> Cue.Say(effect.key, effect.args)
        }
        else -> Cue.Drop("not_a_cue")
    }

    private fun audible(ctx: FeedbackContext): Cue.Drop? = when {
        !ctx.foreground -> Cue.Drop("not_foreground")
        ctx.inCall -> Cue.Drop("in_call")
        else -> null
    }
}
