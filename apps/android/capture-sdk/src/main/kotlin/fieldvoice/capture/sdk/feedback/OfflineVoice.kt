package fieldvoice.capture.sdk.feedback

/**
 * Which voice speaks the phone's lines (Rscribe T7.9, D3: "on the phone, with an offline voice").
 *
 * A network voice sends every line to the engine's vendor, so it is never used, not even while online: the
 * on-prem rule allows no outside service in the speech path. The order:
 *
 * 1. [SYSTEM]: an installed system voice for English that needs no network (`Voice.isNetworkConnectionRequired`
 *    false, not flagged `notInstalled`). Fast, no extra memory.
 * 2. [BUNDLED]: the app's own voice (Kitten nano int8 through sherpa-onnx, [BundledVoice]) when its files are on
 *    the phone.
 * 3. [NONE]: no spoken lines. The earcons and haptics still play, each line is shown on screen instead, and the
 *    home screen warns (`CaptureSdk.speechVoice`).
 */
enum class VoiceSource(val wire: String) {
    SYSTEM("system"), BUNDLED("bundled"), NONE("none");

    companion object {
        fun ofWire(w: String?): VoiceSource? = entries.firstOrNull { it.wire == w }
    }
}

/** A system TTS voice as [OfflineVoice.pick] sees it (android.speech.tts.Voice, without Android). */
data class VoiceInfo(
    val name: String,
    /** `Locale.language`: "en" (some engines give the ISO 639-2 "eng"). */
    val language: String,
    /** `Locale.country`: "US", "GB", … (or "USA"); may be empty. */
    val country: String,
    val networkRequired: Boolean,
    /** The engine lists it but its data isn't downloaded (`TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED`). */
    val notInstalled: Boolean,
    /** `Voice.QUALITY_*`: 100 very low … 500 very high. */
    val quality: Int,
    /** `Voice.LATENCY_*`: 100 very low … 500 very high. */
    val latency: Int,
)

object OfflineVoice {
    /**
     * The best offline English voice, or null. Prefers US English (the pilot is US only), then quality,
     * then lower latency, then the name (so the pick is stable).
     */
    fun pick(voices: Collection<VoiceInfo>): VoiceInfo? = voices
        .filter { !it.networkRequired && !it.notInstalled && it.language.lowercase() in ENGLISH }
        .sortedWith(
            compareByDescending<VoiceInfo> { it.country.uppercase() in US }
                .thenByDescending { it.quality }
                .thenBy { it.latency }
                .thenBy { it.name },
        )
        .firstOrNull()

    private val ENGLISH = setOf("en", "eng")
    private val US = setOf("US", "USA")
}
