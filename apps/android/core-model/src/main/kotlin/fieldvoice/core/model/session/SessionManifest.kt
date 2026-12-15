package fieldvoice.core.model.session

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** manifest.json, written last when a Session is sealed (schemas/session-manifest.schema.json). */
@Serializable
data class SessionManifest(
    val schemaVersion: String,
    val sessionId: String,
    val shiftId: String,
    val purpose: SessionPurpose,
    val tool: Tool,
    val app: App,
    val device: Device,
    val userId: String,
    val tz: String,
    val boot: Int,
    val createdUtcMs: Long,
    val start: Start,
    val end: End,
    val audio: Audio,
    val engines: Engines,
    val files: Files,
    val privacy: Privacy,
    val parentReportId: String? = null,
    val slot: String? = null,
    val orgId: String? = null,
    val locale: String? = null,
    val durationMs: Long? = null,
    val urgentHint: Boolean? = null,
    val location: LocationInfo? = null,
    /** Reserved for tier-2 security (ADR-0002); passed through untouched. */
    val integrity: JsonObject? = null,
    /** Hardened mode only (10 §4.3, T5.7): the Session's data key wrapped for the org's upload key. */
    val enc: Enc? = null,
) {
    init {
        require(purpose != SessionPurpose.SLOT_ANSWER || (parentReportId != null && slot != null)) {
            "a slot_answer needs parent_report_id and slot"
        }
    }

    @Serializable data class Tool(val id: String, val version: String, val pipelineId: String, val reportTypeHint: String? = null)
    @Serializable data class App(val `package`: String, val versionName: String, val versionCode: Int, val sdkVersion: String)
    @Serializable data class Device(
        val deviceId: String, val manufacturer: String, val model: String, val androidSdk: Int, val pageSize: Int? = null,
    )
    @Serializable data class Start(
        val trigger: Trigger, val monoNs: Long, val epoch: Int, val frame: Long, val preRollMs: Int,
        val speechStartFrame: Long? = null,
    )
    @Serializable data class End(
        val reason: EndReason, val monoNs: Long, val epoch: Int, val frame: Long, val speechEndFrame: Long? = null,
    )
    @Serializable data class Audio(
        val codec: String, val sampleRate: Int, val channels: Int, val bits: Int, val source: AudioSource,
        val chunkMs: Int, val chunks: List<ChunkEntry>, val routes: List<Route>? = null, val gapsMsTotal: Long? = null,
    )
    @Serializable data class Route(val epoch: Int, val deviceType: String, val deviceName: String? = null)
    @Serializable data class ChunkEntry(
        val seq: Int, val file: String, val epoch: Int, val startFrame: Long, val frames: Long, val bytes: Long, val sha256: String,
    )
    @Serializable data class Engines(val wake: EngineId, val vad: EngineId, val draftAsr: EngineId? = null)
    @Serializable data class EngineId(val id: String? = null, val modelId: String? = null)
    @Serializable data class LocationInfo(
        val permission: String? = null, val servicesOn: Boolean? = null,
        val trailFromMonoNs: Long? = null, val trailPoints: Int? = null,
    )
    @Serializable data class Files(val events: FileRef, val trail: FileRef? = null, val draft: FileRef? = null)
    @Serializable data class FileRef(val name: String, val bytes: Long, val sha256: String, val lines: Int? = null)
    @Serializable data class Privacy(val consentNoticeVersion: String, val retentionClass: String, val legalHold: Boolean? = null)

    /**
     * 12 R3's `enc` block. [wrappedDek] is base64url (no padding) of an RFC 9180 HPKE base-mode message,
     * `enc ‖ ciphertext`, sealed to the upload key [kid] with info `fv1|dek|session-<session_id>` and no AAD.
     * Its plaintext is the Session's Tink StreamingAead keyset ([DEK_FORMAT]); every package file is in the
     * record format of `StreamingFileCipher` ([FILE_FORMAT]).
     */
    @Serializable data class Enc(val alg: String, val kid: String, val wrappedDek: String, val dekFormat: String, val fileFormat: String) {
        companion object {
            const val ALG = "HPKE-Base-P256-SHA256-AES256GCM"
            const val DEK_FORMAT = "tink-keyset"
            const val FILE_FORMAT = "fve1"

            /** No defaults in the class itself: FieldVoiceJson omits default values, and every field is required. */
            fun of(kid: String, wrappedDek: String) = Enc(ALG, kid, wrappedDek, DEK_FORMAT, FILE_FORMAT)

            /** The HPKE info a Session's wrapped key is bound to. */
            fun info(sessionId: String): ByteArray = "fv1|dek|session-$sessionId".toByteArray(Charsets.UTF_8)
        }
    }

    companion object {
        const val SCHEMA_VERSION = "1.0"
    }
}
