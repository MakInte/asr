package fieldvoice.wakeword.sherpa

import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.WakeWordEngine
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * [WakeWordEngine] on sherpa-onnx keyword spotting (08 §1.4, §4.3).
 *
 * One sherpa stream per [KeywordSet], built in [prepare], so switching sets never reloads the
 * model. Feeding follows 08 §4.3: `acceptWaveform`, then `decode` while `isReady`; a non-empty
 * result is a hit, after which the stream must be `reset`.
 *
 * **Frames.** sherpa's token timestamps are relative to the decoder's last reset, and sherpa
 * also resets on its own after 1.5 s of trailing silence, which the binding doesn't expose. So
 * timestamps can't be mapped to absolute frames (08 §4.3's `streamStart + t·16000` is wrong).
 * Instead: `endFrame` = end of the audio decoded when the hit fired (phrase end + decode
 * latency), and `startFrame` = `endFrame` − token span − [startMarginFrames], clamped to the
 * stream origin. That errs early, which is the safe side for pre-roll (the server trims). The
 * host replay measures both errors (evals/wakeword/report.json).
 *
 * **Score.** The sherpa result has no confidence, so [Detection.score] is null.
 */
class SherpaKwsEngine(
    private val backend: KwsBackend,
    override val modelId: String,
    private val tokenTable: Map<String, String> = GigaspeechKwsTokens.TABLE,
    /** Single words' pieces, for phrases not in [tokenTable] (Rscribe T8.5: keywords made on the phone). */
    private val wordTable: Map<String, String> = GigaspeechKwsTokens.WORDS,
    private val startMarginFrames: Long = DEFAULT_START_MARGIN_FRAMES,
) : WakeWordEngine {
    override val id: String = ENGINE_ID
    override val preferredChunkFrames: Int = 640

    private var sets: Map<String, KeywordSet> = emptyMap()
    private val streams = HashMap<String, KwsStream>()
    private var boost = 0f
    private var active: KwsStream? = null
    override var activeSet: String? = null; private set
    private var epoch = 0
    private var origin = FramePos(0)
    private var next = FramePos(0)
    private var floats = FloatArray(preferredChunkFrames)

    override fun prepare(sets: List<KeywordSet>) {
        val byName = sets.associateBy { it.name }
        require(byName.size == sets.size) { "duplicate keyword set names" }
        val built = byName.mapValues { (_, set) -> backend.createStream(keywordsString(set, boost)) }
        closeStreams()
        this.sets = byName
        streams.putAll(built)
        active = activeSet?.let { streams[it] }
        if (active == null) activeSet = null
    }

    override fun activate(setName: String, at: FramePos, epoch: Int) {
        val stream = streams[setName] ?: throw IllegalArgumentException("keyword set '$setName' was not prepared")
        active = stream
        activeSet = setName
        this.epoch = epoch
        restartAt(at)
    }

    override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection> {
        val stream = active ?: return emptyList()
        require(off >= 0 && frames >= 0 && off + frames <= pcm.size) { "bad range off=$off frames=$frames size=${pcm.size}" }
        if (frames == 0) return emptyList()
        if (firstFrame != next) restartAt(firstFrame)
        if (floats.size != frames) floats = FloatArray(frames)
        for (i in 0 until frames) floats[i] = pcm[off + i] / 32_768f
        stream.acceptWaveform(floats)
        next = firstFrame + frames.toLong()

        var out: MutableList<Detection>? = null
        while (stream.isReady()) {
            stream.decode()
            val hit = stream.keyword() ?: continue
            stream.reset()
            val keyword = sets.getValue(activeSet!!).keywords.firstOrNull { it.id == hit.label } ?: continue
            val end = next
            val span = if (hit.timestamps.isEmpty()) 0L
                else ((hit.timestamps.last() - hit.timestamps.first()) * KWS_SAMPLE_RATE).roundToLong()
            val start = FramePos(max(origin.value, end.value - span - startMarginFrames))
            (out ?: ArrayList<Detection>(1).also { out = it }) +=
                Detection(keyword, null, id, modelId, epoch, start, end)
        }
        return out ?: emptyList()
    }

    override fun reset(at: FramePos) = restartAt(at)

    override fun setThresholdBoost(delta: Float) {
        if (delta == boost) return
        boost = delta
        val current = activeSet
        prepare(sets.values.toList())
        if (current != null) activate(current, next, epoch)
    }

    override fun close() {
        closeStreams()
        active = null
        activeSet = null
        backend.close()
    }

    private fun restartAt(at: FramePos) {
        active?.reset()
        origin = at
        next = at
    }

    private fun closeStreams() {
        streams.values.forEach { it.close() }
        streams.clear()
    }

    /** sherpa keyword lines for [set], `/`-separated (`createStream(keywords)`): one per way a keyword is said, all under its id. */
    fun keywordsString(set: KeywordSet, thresholdBoost: Float = 0f): String =
        set.keywords.flatMap { k ->
            tokensOf(k).map { t -> "$t :${fmt(k.boost)} #${fmt((k.threshold + thresholdBoost).coerceIn(0f, 1f))} @${k.id}" }
        }.joinToString("/")

    override fun canSpell(k: Keyword): Boolean = k.tokens != null || k.spoken.all { spell(it) != null }

    private fun tokensOf(k: Keyword): List<String> =
        k.tokens?.let(::listOf) ?: k.spoken.map { said ->
            spell(said) ?: throw IllegalArgumentException("no $modelId tokens for '$said' (${k.id}); run tools/kws-tokens.py")
        }

    /**
     * The pieces of [said]: from the phrase table, else word by word (SentencePiece never joins pieces across a
     * space, so that is the same spelling); null when a word is in neither.
     */
    fun spell(said: String): String? {
        val p = said.lowercase(Locale.ROOT).trim()
        tokenTable[p]?.let { return it }
        val words = p.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        return words.map { wordTable[it] ?: return null }.joinToString(" ")
    }

    private fun fmt(f: Float) = String.format(Locale.ROOT, "%.3f", f)

    companion object {
        const val ENGINE_ID = "sherpa-kws"
        /**
         * 1.0 s. With 0.5 s the host replay put the start up to 0.41 s *after* the speech start
         * (the first token's timestamp lags its onset, plus the 0.32 s decode chunk); 1.0 s made
         * every measured start early (evals/wakeword/report.json).
         */
        const val DEFAULT_START_MARGIN_FRAMES = 16_000L
    }
}
