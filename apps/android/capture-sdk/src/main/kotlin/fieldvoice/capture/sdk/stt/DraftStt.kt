package fieldvoice.capture.sdk.stt

import fieldvoice.core.model.SessionId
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

    private val wordsJson = Json { encodeDefaults = false }
    fun wordsJson(words: List<DraftWord>): String = wordsJson.encodeToString(ListSerializer(DraftWord.serializer()), words)
    fun words(json: String): List<DraftWord> = wordsJson.decodeFromString(ListSerializer(DraftWord.serializer()), json)
}

/**
 * Makes a sealed Session's draft transcript (T5.16) and keeps it in Room's `draft_transcript`, which the
 * review screen and T5.17's upload read. Runs only on the Session's evidence audio, read back from its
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
) {
    sealed interface Outcome {
        data class Saved(val transcript: DraftTranscript) : Outcome
        data class Skipped(val reason: String) : Outcome
    }

    fun run(id: SessionId): Outcome {
        if (existing(id) != null) return Outcome.Skipped("exists")
        if (tooHot()) return Outcome.Skipped("thermal")
        val pcm = audio(id) ?: return Outcome.Skipped("audio_unreadable")
        if (pcm.isEmpty()) return Outcome.Skipped("no_audio")
        val t = engine().use { it.transcribe(pcm) }
        save(
            DraftTranscriptEntity(
                sessionId = id.value,
                engine = t.engine,
                modelId = t.modelId,
                text = t.text,
                wordsJson = DraftStt.wordsJson(t.words),
                createdUtcMs = nowUtcMs(),
            ),
        )
        return Outcome.Saved(t)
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
            )
            is Outcome.Skipped -> mapOf("outcome" to "skipped", "reason" to o.reason)
        }
    }
}
