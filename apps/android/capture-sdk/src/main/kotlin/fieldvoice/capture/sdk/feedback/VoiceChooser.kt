package fieldvoice.capture.sdk.feedback

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Chooses the voice that says the phone's lines (Rscribe T7.9), in [VoiceSource]'s order: an offline system
 * voice, else the bundled voice, else none. Blocks (the engine's start, the model's load): never on the main thread.
 */
internal object VoiceChooser {
    private const val INIT_TIMEOUT_MS = 5_000L

    fun choose(context: Context, models: File?, attrs: AudioAttributes, log: (String, Map<String, Any?>) -> Unit): LineVoice? {
        system(context, log)?.let { (tts, voice) ->
            tts.setAudioAttributes(attrs)
            return SystemLineVoice(tts, voice)
        }
        if (models != null && BundledVoice.available(models)) {
            val bundled = BundledLineVoice(BundledVoice.files(models), attrs, log)
            if (bundled.load()) return bundled
            bundled.release()
        }
        return null
    }

    /** What [choose] would pick, without keeping it (for the home screen's warning before a shift). */
    fun probe(context: Context, models: File?, log: (String, Map<String, Any?>) -> Unit): VoiceSource {
        system(context, log)?.let { (tts, _) ->
            tts.shutdown()
            return VoiceSource.SYSTEM
        }
        return if (models != null && BundledVoice.available(models)) VoiceSource.BUNDLED else VoiceSource.NONE
    }

    /** The system engine set to its best offline voice, or null (no engine, a slow start, only network voices). */
    private fun system(context: Context, log: (String, Map<String, Any?>) -> Unit): Pair<TextToSpeech, android.speech.tts.Voice>? {
        val ready = CountDownLatch(1)
        val ok = AtomicBoolean()
        val tts = TextToSpeech(context.applicationContext) { status ->
            ok.set(status == TextToSpeech.SUCCESS)
            ready.countDown()
        }
        if (!ready.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS) || !ok.get()) {
            log("tts_system_unavailable", mapOf("engine" to tts.defaultEngine))
            tts.shutdown()
            return null
        }
        val voices = try {
            tts.voices.orEmpty()
        } catch (_: RuntimeException) {
            emptySet()
        }
        val pick = OfflineVoice.pick(voices.map(SystemLineVoice::info))
        val voice = pick?.let { p -> voices.firstOrNull { it.name == p.name } }
        if (voice == null || tts.setVoice(voice) != TextToSpeech.SUCCESS) {
            log(
                "tts_no_offline_voice",
                mapOf("engine" to tts.defaultEngine, "voices" to voices.size, "network_only" to voices.count { it.isNetworkConnectionRequired }),
            )
            tts.shutdown()
            return null
        }
        return tts to voice
    }
}
