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

    companion object {
        const val SCHEMA_VERSION = "1.0"
    }
}
