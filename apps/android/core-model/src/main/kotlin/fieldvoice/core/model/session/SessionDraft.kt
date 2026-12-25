package fieldvoice.core.model.session

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * `draft.json` (schemas/draft-transcript.schema.json, plan T5.17): the phone's on-device draft transcript
 * of a Session, a preview from a small model. Listed in the manifest's `files.draft` when it joins the
 * package; the server keeps it but never extracts from it. Word times are ms from the first sample of the
 * Session's audio.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SessionDraft(
    val sessionId: String,
    val engine: SessionManifest.EngineId,
    val createdUtcMs: Long,
    val audioMs: Long,
    val text: String,
    val words: List<Word>,
    val computeMs: Long? = null,
    @EncodeDefault val schemaVersion: String = SCHEMA_VERSION,
) {
    @Serializable data class Word(val w: String, val startMs: Long, val endMs: Long, val conf: Double? = null)

    /** The file's bytes as it goes into the package: one JSON object and a newline. */
    fun encode(): ByteArray = (FieldVoiceJson.encodeToString(serializer(), this) + "\n").toByteArray()

    companion object {
        const val SCHEMA_VERSION = "1.0"
        const val FILE_NAME = "draft.json"

        fun decode(bytes: ByteArray): SessionDraft = FieldVoiceJson.decodeFromString(serializer(), String(bytes, Charsets.UTF_8))
    }
}
