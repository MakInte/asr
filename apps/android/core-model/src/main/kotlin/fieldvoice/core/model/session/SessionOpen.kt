package fieldvoice.core.model.session

import kotlinx.serialization.Serializable

/**
 * Body of `PUT /sessions/{sid}` (schemas/session-open.schema.json): what the phone knows when a Session
 * starts, so chunks can upload while it records (hazard fast path, 09 §4.7). The sealed [SessionManifest]
 * follows with finalize and must repeat the immutable fields unchanged (shift, purpose, device, user,
 * tool, start); [SessionManifest.toOpen] gives the open body a manifest implies.
 */
@Serializable
data class SessionOpen(
    val schemaVersion: String,
    val sessionId: String,
    val shiftId: String,
    val purpose: SessionPurpose,
    val tool: SessionManifest.Tool,
    val app: SessionManifest.App,
    val device: SessionManifest.Device,
    val userId: String,
    val tz: String,
    val boot: Int,
    val createdUtcMs: Long,
    val start: SessionManifest.Start,
    val engines: SessionManifest.Engines,
    val privacy: SessionManifest.Privacy,
    val parentReportId: String? = null,
    val slot: String? = null,
    val orgId: String? = null,
    val locale: String? = null,
    val urgentHint: Boolean? = null,
    val audio: Audio? = null,
    val location: LocationInfo? = null,
) {
    init {
        require(purpose != SessionPurpose.SLOT_ANSWER || (parentReportId != null && slot != null)) {
            "a slot_answer needs parent_report_id and slot"
        }
    }

    /** The manifest's `audio` without `chunks` and `gaps_ms_total`. */
    @Serializable data class Audio(
        val codec: String, val sampleRate: Int, val channels: Int, val bits: Int, val source: AudioSource,
        val chunkMs: Int, val routes: List<SessionManifest.Route>? = null,
    )

    /** The manifest's `location` without `trail_points`. */
    @Serializable data class LocationInfo(
        val permission: String? = null, val servicesOn: Boolean? = null, val trailFromMonoNs: Long? = null,
    )
}

/** The open body this sealed manifest implies (start-time fields only). */
fun SessionManifest.toOpen(): SessionOpen = SessionOpen(
    schemaVersion = schemaVersion, sessionId = sessionId, shiftId = shiftId, purpose = purpose, tool = tool, app = app,
    device = device, userId = userId, tz = tz, boot = boot, createdUtcMs = createdUtcMs, start = start, engines = engines,
    privacy = privacy, parentReportId = parentReportId, slot = slot, orgId = orgId, locale = locale, urgentHint = urgentHint,
    audio = SessionOpen.Audio(audio.codec, audio.sampleRate, audio.channels, audio.bits, audio.source, audio.chunkMs, audio.routes),
    location = location?.let { SessionOpen.LocationInfo(it.permission, it.servicesOn, it.trailFromMonoNs) },
)
