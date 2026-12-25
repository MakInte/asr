package fieldvoice.core.model.session

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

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
    /**
     * Where this manifest stands in its device registration's seal sequence (red team): set at seal for
     * every enrolled Session; null on a Session sealed before enrolment until it is adopted, and on one
     * sealed by a build before this field.
     */
    val seal: Seal? = null,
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
    /**
     * `seal`: [seq] counts the Sessions this registration (`device.device_id`) sealed, from 1, never reused;
     * [prevSha256] is the lowercase hex SHA-256 of the previous sealed manifest's RFC 8785 bytes (null only
     * for seq 1); [sealedUtcMs] is the phone's wall clock at the seal. `prev_sha256` is always written, as
     * `null` for seq 1 ([SealSerializer]: [FieldVoiceJson] leaves other nulls out).
     */
    @Serializable(with = SealSerializer::class) data class Seal(val seq: Long, val prevSha256: String?, val sealedUtcMs: Long) {
        init {
            require(seq >= 1) { "seal seq starts at 1" }
            require(prevSha256 == null || HEX64.matches(prevSha256)) { "prev_sha256 is 64 lowercase hex" }
            require((seq == 1L) == (prevSha256 == null)) { "prev_sha256 is null exactly for seq 1" }
        }

        private companion object {
            val HEX64 = Regex("[0-9a-f]{64}")
        }
    }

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

/** `seal` as JSON, `prev_sha256` included when null (the contract writes `null` for seq 1). JSON only. */
object SealSerializer : KSerializer<SessionManifest.Seal> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("fieldvoice.SessionManifest.Seal") {
        element<Long>("seq")
        element<String?>("prev_sha256")
        element<Long>("sealed_utc_ms")
    }

    override fun serialize(encoder: Encoder, value: SessionManifest.Seal) {
        val json = encoder as? JsonEncoder ?: throw SerializationException("seal is JSON only")
        json.encodeJsonElement(
            buildJsonObject {
                put("seq", value.seq)
                put("prev_sha256", value.prevSha256?.let(::JsonPrimitive) ?: JsonNull)
                put("sealed_utc_ms", value.sealedUtcMs)
            },
        )
    }

    override fun deserialize(decoder: Decoder): SessionManifest.Seal {
        val json = decoder as? JsonDecoder ?: throw SerializationException("seal is JSON only")
        val o = json.decodeJsonElement().jsonObject
        fun field(name: String) = o[name] ?: throw SerializationException("seal.$name missing")
        return try {
            SessionManifest.Seal(
                seq = field("seq").jsonPrimitive.long,
                prevSha256 = (field("prev_sha256") as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull,
                sealedUtcMs = field("sealed_utc_ms").jsonPrimitive.long,
            )
        } catch (e: IllegalArgumentException) {
            throw SerializationException("seal: ${e.message}")
        }
    }
}
