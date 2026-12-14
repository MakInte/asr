package fieldvoice.capture.sdk.stt

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionDraft
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.storage.db.DraftTranscriptEntity
import fieldvoice.wakeword.api.DraftAsr
import fieldvoice.wakeword.api.DraftTranscript
import fieldvoice.wakeword.api.DraftWord
import fieldvoice.wakeword.sherpa.SherpaAsrConfig
import fieldvoice.wakeword.sherpa.SherpaAsrModelFiles
import fieldvoice.wakeword.sherpa.SherpaDraftAsr
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The on-device draft STT model (T5.16). Like the wake word, it is not in the APK yet: it lives under
 * `<noBackupFilesDir>/models/stt/<model>` (tools/push-models.sh) until T5.13 ships it in an install-time
 * asset pack. Without it the app makes no draft and nothing else changes.
 */
object DraftStt {
    fun dir(models: File): File = File(models, "stt/${SherpaAsrModelFiles.PILOT}")

    fun available(models: File): Boolean = SherpaAsrModelFiles.pilot(dir(models)).missing().isEmpty()

    /** Loads the model (≈ 140 MB of int8 weights): on a background thread, and close it after use. */
    fun create(models: File, config: SherpaAsrConfig = SherpaAsrConfig()): DraftAsr {
        val files = SherpaAsrModelFiles.pilot(dir(models))
        return SherpaDraftAsr(SherpaAndroidAsrBackend(files, config), files.modelId)
    }

    /** What the manifest records as the draft engine (`engines.draft_asr`) when the model is on the device. */
    val engine: SessionManifest.EngineId =
        SessionManifest.EngineId(SherpaDraftAsr.ENGINE_ID, SherpaAsrModelFiles.pilot(File(".")).modelId)

    /** `draft.json` for [t] (T5.17): confidences rounded to 3 places, words cut to the schema's 128 chars. */
    fun sessionDraft(id: SessionId, t: DraftTranscript, createdUtcMs: Long): SessionDraft {
        val words = t.words.filter { it.w.isNotEmpty() }.map {
            SessionDraft.Word(
                w = it.w.take(MAX_WORD), startMs = it.startMs, endMs = it.endMs,
                conf = it.conf?.let { c -> Math.round(c.toDouble().coerceIn(0.0, 1.0) * 1000) / 1000.0 },
            )
        }
        return SessionDraft(
            sessionId = id.value, engine = SessionManifest.EngineId(t.engine, t.modelId), createdUtcMs = createdUtcMs,
            audioMs = t.audioMs, text = words.joinToString(" ") { it.w }, words = words, computeMs = t.computeMs,
        )
    }

    private const val MAX_WORD = 128

    private val wordsJson = Json { encodeDefaults = false }
    fun wordsJson(words: List<DraftWord>): String = wordsJson.encodeToString(ListSerializer(DraftWord.serializer()), words)
    fun words(json: String): List<DraftWord> = wordsJson.decodeFromString(ListSerializer(DraftWord.serializer()), json)
}

/**
 * Makes a sealed Session's draft transcript (T5.16) and keeps it in Room's `draft_transcript`, which the
 * review screen previews (T5.17), then offers it to the package as `draft.json` ([attach]) so it uploads
 * with the Session when the upload hasn't started yet. Runs only on the Session's evidence audio, read back from its
 * package after the seal, never on the idle stream (10 §4). The model is loaded per run and closed, so
 * its memory is held only while it works.
 *
 * Skips (and says why) when a draft already exists, when the phone is hot (08 E17: none at SEVERE or
 * worse), or when the audio can't be read: purged, or a hardened Session while the phone is locked
 * (its key needs an unlock, 10 §4.3).
 */
class DraftTranscriber(
    private val engine: () -> DraftAsr,
    private val audio: (SessionId) -> ShortArray?,
    private val existing: (SessionId) -> DraftTranscriptEntity?,
    private val save: (DraftTranscriptEntity) -> Unit,
    private val tooHot: () -> Boolean,
    private val nowUtcMs: () -> Long,
    /**
     * Puts `draft.json` into the sealed package if the upload hasn't started (T5.17, `DraftAttacher`);
     * returns what happened, for telemetry.
     */
    private val attach: (SessionDraft) -> String = { "off" },
) {
    sealed interface Outcome {
        /** [packaged]: the attach outcome (`attached`, `upload_started`, `leased`, `hardened`, `failed`). */
        data class Saved(val transcript: DraftTranscript, val packaged: String) : Outcome
        data class Skipped(val reason: String) : Outcome
    }

    fun run(id: SessionId): Outcome {
        if (existing(id) != null) return Outcome.Skipped("exists")
        if (tooHot()) return Outcome.Skipped("thermal")
        val pcm = audio(id) ?: return Outcome.Skipped("audio_unreadable")
        if (pcm.isEmpty()) return Outcome.Skipped("no_audio")
        val t = engine().use { it.transcribe(pcm) }
        val now = nowUtcMs()
        // Room first: the review preview reads it, whether or not the draft joins the package.
        save(
            DraftTranscriptEntity(
                sessionId = id.value,
                engine = t.engine,
                modelId = t.modelId,
                text = t.text,
                wordsJson = DraftStt.wordsJson(t.words),
                createdUtcMs = now,
            ),
        )
        val packaged = try {
            attach(DraftStt.sessionDraft(id, t, now))
        } catch (e: Exception) { // the package can't be written now: the draft still previews on the phone
            "failed"
        }
        return Outcome.Saved(t, packaged)
    }

    companion object {
        /** Telemetry for an outcome: sizes and times only, never words (10 §9, the Redactor's rule). */
        fun fields(o: Outcome): Map<String, Any?> = when (o) {
            is Outcome.Saved -> mapOf(
                "outcome" to "saved",
                "model" to o.transcript.modelId,
                "audio_ms" to o.transcript.audioMs,
                "compute_ms" to o.transcript.computeMs,
                "rtf" to "%.3f".format(java.util.Locale.ROOT, o.transcript.rtf),
                "words" to o.transcript.words.size,
                "package" to o.packaged,
            )
            is Outcome.Skipped -> mapOf("outcome" to "skipped", "reason" to o.reason)
        }
    }
}
