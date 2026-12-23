package fieldvoice.capture.sdk.kws

import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.ListenTuning
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.sherpa.SherpaKwsEngine
import fieldvoice.wakeword.sherpa.SherpaModelFiles
import fieldvoice.wakeword.sherpa.SileroVad
import java.io.File

/**
 * The wake word on a device (T3.2). The models are not in the APK (T1.9): they live under
 * `<noBackupFilesDir>/models`, laid out like `tools/fetch-models.sh` output
 * (`kws/<model>/…`, `vad/silero_vad.onnx`), put there by `tools/push-models.sh` for now. Without
 * them the app records by button only.
 */
object Listening {
    fun kwsDir(models: File): File = File(models, "kws/${SherpaModelFiles.GIGASPEECH_3_3M}")

    /** Every model file is present. */
    fun available(models: File): Boolean =
        SherpaModelFiles.gigaspeech(kwsDir(models)).missing().isEmpty() && SileroVad.modelFile(models).isFile

    /** What the manifest records as the wake and VAD engines when [available]. */
    val engines: SessionManifest.Engines = SessionManifest.Engines(
        wake = SessionManifest.EngineId(SherpaKwsEngine.ENGINE_ID, SherpaModelFiles.gigaspeech(File(".")).modelId),
        vad = SessionManifest.EngineId(SileroVad.ENGINE_ID, SileroVad.SILERO_V4),
    )

    /** Loads both engines (≈ 300 ms on the emulator, T3.1): call on the capture thread, not the main one. */
    fun create(models: File, tuning: ListenTuning = ListenTuning()): RingListener {
        val engine = SherpaAndroidBackend.engine(kwsDir(models))
        val vad = try {
            SherpaAndroidVad.detector(models, tuning.vad)
        } catch (t: Throwable) {
            engine.close()
            throw t
        }
        return RingListener(GatedSpotter(engine, vad, tuning.gate), PilotKeywordSets.tuned(tuning))
    }
}

/**
 * A [KeywordListener] built on its first [pump], so the models load on the thread that pumps (the
 * capture state thread) rather than in `Service.onCreate`. If building throws, the controller turns
 * listening off and logs `kws_failed` (buttons still record).
 */
class LazyListener(
    override val engineId: String,
    override val modelId: String,
    private val build: () -> KeywordListener,
) : KeywordListener {
    @Volatile private var delegate: KeywordListener? = null
    private var closed = false

    /** The last asset list, kept for a delegate not yet built (T8.5). */
    @Volatile private var assets: List<Keyword>? = null

    override fun pump(ring: PcmRing, set: KeywordSetName): List<ListenEvent> {
        check(!closed) { "listener closed" }
        if (set == KeywordSetName.NONE && delegate == null) return emptyList()
        val d = delegate ?: build().also { b -> delegate = b; assets?.let(b::listenForAssets) }
        return d.pump(ring, set)
    }

    override fun listenForAssets(keywords: List<Keyword>) {
        assets = keywords
        delegate?.listenForAssets(keywords)
    }

    override fun close() {
        closed = true
        delegate?.close()
        delegate = null
    }
}
