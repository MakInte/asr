package fieldvoice.capture.sdk.kws

import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.audio.RingCursor
import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordRole
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.PilotKeywordSets

/**
 * What the capture controller asks of the listener on each heartbeat (08 §4.1 T2 → T5): read the
 * audio the ring gained since the last call, run it through the VAD and the keyword spotter for
 * [KeywordSetName], and return what was heard, in frame order.
 *
 * Reads through an **analysis** cursor only, so the audio stays in RAM (10 §0 item 1). Keeping audio
 * is the reducer's decision, acted on by the controller's keep cursor.
 */
interface KeywordListener : AutoCloseable {
    /** Engine and model ids, for the manifest's `engines` and the bench sampler. */
    val engineId: String
    val modelId: String

    /**
     * Everything new in [ring] since the last call, heard with [set]. [KeywordSetName.NONE] stops
     * listening (and forgets the cursor). Events from an epoch that ended mid-read are dropped:
     * their frames don't exist in the new epoch.
     */
    fun pump(ring: PcmRing, set: KeywordSetName): List<ListenEvent>

    /**
     * Rscribe T8.5: the register assets near the scouter, as keywords ([fieldvoice.wakeword.api.VoiceCommandKeywords.asset]),
     * listened for in [KeywordSetName.RECORDING] from the next report on. Any thread.
     */
    fun listenForAssets(keywords: List<Keyword>) {}
}

/**
 * [KeywordListener] over a [GatedSpotter] (T3.1: Silero VAD gating sherpa-onnx KWS).
 *
 * - A new audio epoch (recorder restart) reopens the cursor at the ring's head and restarts the gate.
 * - A set change activates the new set at the cursor's position; the gate keeps its state, so a
 *   switch mid-speech keeps listening (the wake phrase's tail isn't re-heard with the recording set).
 * - An overrun (this thread fell more than the ring behind) jumps the cursor; the spotter restarts at
 *   the new position by itself.
 * - Rscribe T8.5: a switch to RECORDING just after a wake phrase hears again from the end of that phrase
 *   ([GatedSpotter.activate] rehear), so a voice command said in the same breath ("okay Rscribe, mark fixed") isn't
 *   cut. The register assets near the scouter ([listenForAssets]) join the RECORDING set at the next switch to it.
 * - REVIEW ↔ REVIEW_TTS (the read-back's threshold boost, T4.4) waits while the spotter is being fed:
 *   a set switch restarts the decoder, so switching mid-utterance would cut a "yes confirm" said
 *   across the end of the read-back. It happens at the next quiet gap instead.
 *
 * One thread (the capture state thread). The block buffer is zeroed after every pump.
 */
class RingListener(
    private val spotter: GatedSpotter,
    private val sets: List<KeywordSet> = PilotKeywordSets.tuned(),
    private val blockFrames: Int = BLOCK_FRAMES,
) : KeywordListener {
    init {
        require(blockFrames > 0) { "blockFrames must be > 0" }
        val names = sets.map { it.name }.toSet()
        val missing = LISTENED.map { it.setName }.filterNot { it in names }
        require(missing.isEmpty()) { "keyword sets missing: $missing" }
        spotter.engine.prepare(sets)
    }

    override val engineId: String get() = spotter.engine.id
    override val modelId: String get() = spotter.engine.modelId

    private val buf = ShortArray(blockFrames)
    private var cursor: RingCursor? = null
    private var active = KeywordSetName.NONE

    /** Frames read from the ring since creation (the bench sampler's "KWS frames"). */
    var framesHeard = 0L; private set

    /** The last wake phrase heard, and the epoch it was heard in (for the rehear). */
    private var lastWake: Pair<Detection, Int>? = null

    /** Asset keywords waiting for the next RECORDING switch; null when the prepared ones are current. */
    @Volatile private var pendingAssets: List<Keyword>? = null
    private var assets: List<Keyword> = emptyList()

    /** The asset keywords the RECORDING set has now (tests and the bench). */
    val assetKeywords: List<Keyword> get() = assets

    override fun listenForAssets(keywords: List<Keyword>) {
        pendingAssets = keywords.filter { it.role == KeywordRole.COMMAND && spotter.engine.canSpell(it) }
            .distinctBy { it.id }.take(MAX_ASSETS)
    }

    override fun pump(ring: PcmRing, set: KeywordSetName): List<ListenEvent> {
        if (set == KeywordSetName.NONE) {
            stop()
            return emptyList()
        }
        var c = cursor
        if (c == null || c.epoch != ring.epoch) {
            c = ring.openAnalysisCursor("kws")
            cursor = c
            active = KeywordSetName.NONE
        }
        if (set != active && !(boostOnly(active, set) && spotter.isOpen)) {
            if (set == KeywordSetName.RECORDING) prepareAssets()
            spotter.activate(set.setName, c.position, c.epoch.index, rehear(set, c.position, c.epoch.index))
            active = set
        }
        val out = ArrayList<ListenEvent>(0)
        try {
            while (true) {
                val first = c.position
                val n = c.read(buf, 0, blockFrames)
                when {
                    n > 0 -> {
                        framesHeard += n
                        val heard = spotter.accept(buf, 0, n, first)
                        heard.forEach { e ->
                            if (e is ListenEvent.Keyword && e.detection.keyword.role == KeywordRole.START) lastWake = e.detection to c.epoch.index
                        }
                        out += heard
                    }
                    n == PcmRing.OVERRUN -> continue
                    n == PcmRing.EPOCH_ENDED -> {
                        stop()
                        return emptyList()
                    }
                    else -> break
                }
            }
        } finally {
            buf.fill(0)
        }
        return out
    }

    override fun close() {
        stop()
        spotter.close()
    }

    /** The set this listener runs now (NONE when stopped); may lag the requested one (see the class notes). */
    val activeSet: KeywordSetName get() = active

    /**
     * Where RECORDING should hear from: the end of the wake phrase that started it (less [REHEAR_MARGIN_FRAMES]: a
     * phrase is reported after its last token, and a command may start under the trailing blanks), never before
     * the phrase's own start. Null when no wake phrase ended in the last [REHEAR_WINDOW_FRAMES].
     */
    private fun rehear(set: KeywordSetName, at: FramePos, epoch: Int): FramePos? {
        if (set != KeywordSetName.RECORDING) return null
        val (wake, wakeEpoch) = lastWake ?: return null
        lastWake = null
        if (wakeEpoch != epoch || at.value - wake.endFrame.value !in 0..REHEAR_WINDOW_FRAMES) return null
        return FramePos(maxOf(wake.startFrame.value, wake.endFrame.value - REHEAR_MARGIN_FRAMES))
    }

    /** Puts the waiting asset keywords into the RECORDING set (re-preparing the engine) before it's activated. */
    private fun prepareAssets() {
        val next = pendingAssets ?: return
        pendingAssets = null
        if (next == assets) return
        val name = KeywordSetName.RECORDING.setName
        spotter.engine.prepare(sets.map { if (it.name == name) it.copy(keywords = it.keywords + next) else it })
        assets = next
    }

    private fun boostOnly(a: KeywordSetName, b: KeywordSetName) = a in REVIEW_SETS && b in REVIEW_SETS

    private fun stop() {
        cursor = null
        active = KeywordSetName.NONE
    }

    companion object {
        /** 40 ms, the capture read size (08 §4.1). */
        const val BLOCK_FRAMES = 640

        /** A wake phrase reported more than 1 s before the switch had its own report; no rehear. */
        const val REHEAR_WINDOW_FRAMES = KWS_SAMPLE_RATE * 1L
        const val REHEAR_MARGIN_FRAMES = KWS_SAMPLE_RATE * 4 / 10L
        /** Keywords per set grow the decoder's graph: the nearest this many register assets. */
        const val MAX_ASSETS = 25

        private val LISTENED = KeywordSetName.entries.filter { it != KeywordSetName.NONE }
        private val REVIEW_SETS = setOf(KeywordSetName.REVIEW, KeywordSetName.REVIEW_TTS)
    }
}

/** The [PilotKeywordSets] set each reducer set name selects. */
val KeywordSetName.setName: String
    get() = when (this) {
        KeywordSetName.IDLE -> PilotKeywordSets.IDLE.name
        KeywordSetName.RECORDING -> PilotKeywordSets.RECORDING.name
        KeywordSetName.CLOSING -> PilotKeywordSets.CLOSING.name
        KeywordSetName.REVIEW -> PilotKeywordSets.REVIEW.name
        KeywordSetName.REVIEW_TTS -> PilotKeywordSets.REVIEW_PLAYBACK
        KeywordSetName.ACK -> PilotKeywordSets.ACK.name
        KeywordSetName.NONE -> error("NONE is not a keyword set")
    }
