package fieldvoice.capture.sdk.feedback

import android.content.Context

/**
 * 04 §1.2 quiet / verbose mode, in private SharedPreferences. Verbose (earcons plus short speech) until
 * the worker picks quiet; offering quiet after two weeks is UI work for later.
 */
object FeedbackPrefs {
    private const val PREFS = "fv_feedback"
    private const val KEY_VERBOSE = "verbose"
    private const val KEY_VOICE = "voice_source"

    fun verbose(context: Context): Boolean = prefs(context).getBoolean(KEY_VERBOSE, true)

    fun setVerbose(context: Context, verbose: Boolean) {
        prefs(context).edit().putBoolean(KEY_VERBOSE, verbose).apply()
    }

    /** The voice the phone last chose or probed (T7.9); null before the first time. */
    fun voice(context: Context): VoiceSource? = VoiceSource.ofWire(prefs(context).getString(KEY_VOICE, null))

    fun setVoice(context: Context, source: VoiceSource) {
        prefs(context).edit().putString(KEY_VOICE, source.wire).apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
