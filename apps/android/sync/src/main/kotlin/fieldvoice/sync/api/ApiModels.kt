package fieldvoice.sync.api

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.sync.trust.EcJwk
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// Wire types from schemas/openapi.yaml `components.schemas` that have no JSON Schema of their own.
// Manifest, trail point and review bundle come from core-model. Encode and decode with FieldVoiceJson.

/**
 * RFC 9457 problem with the stable `code` from 09 §2.5. Unknown codes are kept as strings.
 *
 * A 412 `version_conflict` on a report also carries [currentVersion] and the current [report]
 * (openapi.yaml `confirmReport`), kept as JSON so a report the phone can't read doesn't hide the code.
 * A 403 `attestation_failed` carries [reason] and [installId] (T5.3).
 */
@Serializable
data class Problem(
    val type: String,
    val title: String,
    val status: Int,
    val code: String,
    val detail: String? = null,
    val instance: String? = null,
    val requestId: String? = null,
    val currentVersion: Int? = null,
    val report: JsonObject? = null,
    val reason: String? = null,
    val installId: String? = null,
    /** 409 `possible_duplicate` on `createHazardFlag` (T6.37): the open faults of that type within 150 ft. */
    val existing: List<HazardFlag>? = null,
    /** 412 `version_conflict` on `transitionHazardFlag`: the fault as it is now. */
    val flag: HazardFlag? = null,
    /** 409 `already_cleared` on `clearCrewAlert`: the alert as someone else cleared it. */
    val alert: CrewAlert? = null,
)

/** The server's view of a Session (`Session`), not the review bundle's `SessionState`. */
@Serializable
data class ServerSession(
    val id: String,
    val state: String,
    val deviceId: String,
    val userId: String,
    val stage: String? = null,
    val outcome: String? = null,
    val urgent: Boolean? = null,
    /** Over the per-device urgent-hint limit (12 R7): still urgent, but supervisors aren't re-notified. */
    val urgentThrottled: Boolean? = null,
    val t0Utc: String? = null,
    val chunksReceived: Int? = null,
    val chunksExpected: Int? = null,
    val missing: List<Int>? = null,
    val missingEventParts: List<Int>? = null,
)

@Serializable enum class ReceiptStatus { @SerialName("stored") STORED, @SerialName("duplicate") DUPLICATE }

@Serializable
data class ChunkReceipt(
    val status: ReceiptStatus,
    val seq: Int,
    val sha256: String,
    val receivedAt: String? = null,
    /** Stored as FVE1 ciphertext (T5.8); [sha256] is then over the ciphertext. */
    val encrypted: Boolean = false,
)

@Serializable
data class PartReceipt(val status: ReceiptStatus, val part: Int, val sha256: String, val receivedAt: String? = null)

/** `putPartialEvents`: how many lines the server now holds in its copy. */
@Serializable
data class PartialEventsReceipt(val status: String, val events: Int, val sha256: String)

/** `putDraft` (T5.17): the draft transcript is stored (or was already). */
@Serializable
data class DraftReceipt(val status: ReceiptStatus, val sha256: String, val words: Int, val receivedAt: String? = null)

/** `postMetrics` (T5.18): how many histogram points the API took; `forwarded` false when it has no collector. */
@Serializable
data class MetricsReceipt(val points: Int, val forwarded: Boolean)

@Serializable
data class TrailReceipt(val status: ReceiptStatus, val batchId: String, val points: Int)

@Serializable data class ChunkDigest(val seq: Int, val sha256: String)

/**
 * `getConfig` (plan 0.6): the caller's effective settings. Only [jws] counts on the phone: it is checked
 * against the pinned receipt key ([fieldvoice.sync.trust.UploadTrust.verifyConfig]) and its payload used.
 */
@Serializable
data class EffectiveConfig(
    val orgId: String,
    val userId: String,
    val deviceId: String? = null,
    val issuedAt: String,
    val settings: JsonObject,
    val sources: JsonObject? = null,
    val jws: String,
)

/** The signed payload of [EffectiveConfig.jws] (typ `fv-config-effective+jws`). */
@Serializable
data class SignedConfig(
    val orgId: String,
    val userId: String,
    val deviceId: String? = null,
    val issuedAt: String,
    val settings: JsonObject,
)

/**
 * The sealed manifest, its signature by the device key (T5.4: a detached ES256 JWS over the manifest's JCS
 * bytes, [fieldvoice.sync.trust.UploadTrust.signManifest]); the expected chunk set is `manifest.audio.chunks`.
 */
@Serializable
data class FinalizeRequest(val manifest: SessionManifest, val manifestJws: String, val eventsParts: Int)

/**
 * `discardSession` (red team, round-2 contract §3): a sealed Session the worker trashed, as it was sealed and
 * signed, so the server records its seal seq as discarded and drops whatever of it is stored.
 */
@Serializable
data class DiscardRequest(val manifest: SessionManifest, val manifestJws: String)

@Serializable
data class FinalizeResponse(val session: ServerSession, val receipt: FinalizeReceipt? = null)

/**
 * 12 R4 receipt (T5.4). [jws] is the org receipt key's signature over the other four fields; only its
 * verified payload counts ([fieldvoice.sync.trust.UploadTrust.verifyReceipt]), never the unsigned copies
 * here. [endorsements] are the org's key rotations, each signed by the key before. [manifestSha256] is over
 * the manifest's RFC 8785 (JCS) form.
 */
@Serializable
data class FinalizeReceipt(
    val sessionId: String,
    val chunks: List<ChunkDigest>,
    val manifestSha256: String,
    val storedAt: String,
    val jws: String? = null,
    val endorsements: List<String> = emptyList(),
)

/** What a receipt's JWS signs (its payload). */
@Serializable
data class SignedReceipt(val sessionId: String, val chunks: List<ChunkDigest>, val manifestSha256: String, val storedAt: String)

/** The org's receipt-signing key, pinned at enrolment (T5.4). [kid] is [jwk]'s RFC 7638 thumbprint. */
@Serializable data class ReceiptKey(val kid: String, val jwk: EcJwk)

@Serializable
data class DeviceRegistration(
    val installId: String,
    val platform: String,
    val manufacturer: String,
    val model: String,
    val osSdk: Int,
    val appVersion: String,
    /** Base64 SubjectPublicKeyInfo of the Keystore key. */
    val publicKeySpki: String,
    val attestationChain: List<String>? = null,
)

@Serializable data class Device(
    val deviceId: String,
    val enrolledAt: String? = null,
    val receiptKey: ReceiptKey? = null,
    val uploadKey: UploadKey? = null,
)

/**
 * The org's upload key (hardened mode, T5.7, 12 R3), present once the org has one. [jws] is the org receipt
 * key's signature over `{org_id, kid, jwk, alg}`; [endorsements] lead to that key from older ones. Taken only
 * through [fieldvoice.sync.trust.UploadKeyPins.pin], never from these unsigned fields alone.
 */
@Serializable
data class UploadKey(val kid: String, val jwk: EcJwk, val alg: String, val jws: String, val endorsements: List<String> = emptyList())

/** `GET /devices/attestation-challenge` (T5.3): [challenge] is base64url without padding. */
@Serializable data class AttestationChallenge(val challenge: String, val expiresIn: Int)


@Serializable
enum class ConfirmationAction {
    @SerialName("confirm") CONFIRM, @SerialName("cancel") CANCEL,
    @SerialName("location_ok") LOCATION_OK, @SerialName("location_wrong") LOCATION_WRONG,
}

@Serializable enum class ConfirmationChannel { @SerialName("voice") VOICE, @SerialName("screen") SCREEN, @SerialName("auto") AUTO }

@Serializable
data class ConfirmationRequest(
    val action: ConfirmationAction,
    val channel: ConfirmationChannel,
    val utteranceSessionId: String? = null,
    val note: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("op")
sealed interface RevisionOp {
    @Serializable @SerialName("fix_words")
    data class FixWords(val transcriptId: String, val segment: Int, val fromWord: Int, val toWord: Int, val text: String) : RevisionOp

    @Serializable @SerialName("set_field")
    data class SetField(val path: String, val value: JsonElement) : RevisionOp

    @Serializable @SerialName("move_pin")
    data class MovePin(val point: GeoPoint) : RevisionOp

    @Serializable @SerialName("change_type")
    data class ChangeType(val reportType: String) : RevisionOp

    @Serializable @SerialName("set_severity")
    data class SetSeverity(val severity: Severity, val justification: String? = null) : RevisionOp
}

@Serializable data class RevisionRequest(val ops: List<RevisionOp>, val reason: String? = null)

@Serializable data class RevisionAccepted(val revisionId: String, val version: Int, val rerun: String? = null)

/** `postSupportTicket` (T6.21), support-ticket.schema.json. Build it with `fieldvoice.sync.support.SupportBundle`. */
@Serializable
data class SupportTicketRequest(
    val description: String,
    val appVersion: String,
    val osVersion: String,
    val logs: List<String>,
    val queue: SupportQueueState,
)

/** Upload-queue counts for support; counts only, never which Session. */
@Serializable
data class SupportQueueState(
    val sessionsPending: Int,
    val chunksPending: Int,
    val revisionsPending: Int,
    val metricsPending: Int,
    val oldestPendingAgeS: Long? = null,
)

/** A ticket as the worker sees it: status and support's replies (openapi `SupportTicket`). */
@Serializable
data class SupportTicket(
    val id: String,
    val status: String,
    val description: String,
    val createdAt: String,
    val replies: List<SupportReply> = emptyList(),
)

@Serializable
data class SupportReply(val at: String, val message: String)

@Serializable
data class SupportTicketList(val tickets: List<SupportTicket>)

// ---- faults (plan 14 T6.6, T6.12, T6.13) ---------------------------------------------------------

/** A fault's status (15 §3.5). [wire] is the API's spelling. */
@Serializable
enum class FaultStatus(val wire: String) {
    @SerialName("reported") REPORTED("reported"),
    @SerialName("assigned") ASSIGNED("assigned"),
    @SerialName("in_progress") IN_PROGRESS("in_progress"),
    @SerialName("remediated") REMEDIATED("remediated"),
    @SerialName("verified") VERIFIED("verified"),
    @SerialName("cancelled") CANCELLED("cancelled"),
    @SerialName("duplicate") DUPLICATE("duplicate"),
    ;

    /** A red pin: still to be fixed. */
    val open: Boolean get() = this == REPORTED || this == ASSIGNED || this == IN_PROGRESS
}

/** `HazardFlag`: a fault, with [distanceM] in lists and [history] when read alone. */
@Serializable
data class HazardFlag(
    val id: String,
    val version: Int,
    val hazardType: String,
    val severity: Severity,
    val status: FaultStatus,
    val point: GeoPoint,
    val note: String? = null,
    val reportId: String? = null,
    val duplicateOf: String? = null,
    val identifiedBy: String,
    val resolvedBy: String? = null,
    val verifiedBy: String? = null,
    val identifiedByMe: Boolean = false,
    val resolvedByMe: Boolean = false,
    val createdAt: String,
    val updatedAt: String,
    val distanceM: Double? = null,
    val history: List<HazardFlagChange> = emptyList(),
) {
    val lon: Double get() = point.coordinates[0]
    val lat: Double get() = point.coordinates[1]
}

@Serializable
data class HazardFlagChange(
    val version: Int,
    val from: FaultStatus? = null,
    val to: FaultStatus,
    val actor: String,
    val at: String,
    val point: GeoPoint? = null,
    val note: String? = null,
)

@Serializable
data class HazardFlagList(val flags: List<HazardFlag>)

/** `HazardFlagCreate`. [confirmNew]: the worker said no to "Add to the existing report?". */
@Serializable
data class HazardFlagCreate(
    val hazardType: String,
    val severity: Severity,
    val point: GeoPoint,
    val note: String? = null,
    val confirmNew: Boolean? = null,
)

/** `HazardFlagTransition`: [duplicateOf] with, and only with, [FaultStatus.DUPLICATE]. */
@Serializable
data class HazardFlagTransition(
    val to: FaultStatus,
    val point: GeoPoint? = null,
    val duplicateOf: String? = null,
    val note: String? = null,
)

// ---- crew alerts (plan 3.1, 14 T6.15) -----------------------------------------------------------

/** What another crew can warn about. [wire] is the API's spelling. */
@Serializable
enum class CrewAlertType(val wire: String) {
    @SerialName("roadblock") ROADBLOCK("roadblock"),
    @SerialName("flooding") FLOODING("flooding"),
}

/** `CrewAlert.status`: the server's view when it answered; the phone also checks [CrewAlert.expiresAt] itself. */
@Serializable
enum class CrewAlertStatus {
    @SerialName("active") ACTIVE,
    @SerialName("expired") EXPIRED,
    @SerialName("cleared") CLEARED,
}

/** `CrewAlert`: a roadblock or flooding one crew reported for the others; [distanceM] in lists near a point. */
@Serializable
data class CrewAlert(
    val id: String,
    val version: Int,
    val alertType: CrewAlertType,
    val status: CrewAlertStatus,
    val point: GeoPoint,
    val note: String? = null,
    val stormEventId: String? = null,
    val createdBy: String,
    val createdAt: String,
    val expiresAt: String,
    val clearedBy: String? = null,
    val clearedAt: String? = null,
    val distanceM: Double? = null,
) {
    val lon: Double get() = point.coordinates[0]
    val lat: Double get() = point.coordinates[1]
}

@Serializable
data class CrewAlertList(val alerts: List<CrewAlert>)

/** The body of `createCrewAlert`. */
@Serializable
data class CrewAlertCreate(val alertType: CrewAlertType, val point: GeoPoint, val note: String? = null)

/** The optional body of `clearCrewAlert`. */
@Serializable
data class CrewAlertClear(val note: String? = null)

// ---- work orders and ETR (plan 3.3, 14 T6.19) ---------------------------------------------------

/** `WorkOrder.status`. [wire] is the API's spelling. */
@Serializable
enum class WorkOrderStatus(val wire: String) {
    @SerialName("open") OPEN("open"),
    @SerialName("assigned") ASSIGNED("assigned"),
    @SerialName("in_progress") IN_PROGRESS("in_progress"),
    @SerialName("complete") COMPLETE("complete"),
    @SerialName("cancelled") CANCELLED("cancelled"),
    ;

    /** Still being worked: its ETR counts down and may be set. */
    val active: Boolean get() = this == OPEN || this == ASSIGNED || this == IN_PROGRESS
}

/** One fault on a work order, as the work order lists it. */
@Serializable
data class WorkOrderFlag(val id: String, val hazardType: String, val severity: String, val status: String, val point: GeoPoint)

/** `WorkOrder`: the crew's job. [etr] is the estimated time of restoration, ISO 8601, or null when none is set. */
@Serializable
data class WorkOrder(
    val id: String,
    val version: Int,
    val stormEventId: String? = null,
    val crewId: String? = null,
    val status: WorkOrderStatus,
    val priority: Int,
    val etr: String? = null,
    val note: String? = null,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String,
    val flags: List<WorkOrderFlag> = emptyList(),
)

@Serializable
data class WorkOrderList(val workOrders: List<WorkOrder>)

/** The `updateWorkOrder` fields a crew may send: its ETR (set or [clearEtr]) and the status moves. */
@Serializable
data class WorkOrderPatch(
    val etr: String? = null,
    val clearEtr: Boolean? = null,
    val status: WorkOrderStatus? = null,
    val reason: String? = null,
)

// ---- the scouter's state (Rscribe T7.11, T7.12) -------------------------------------------------

/** `ScouterStateName`. [wire] is the API's spelling. `reporting`: a Session is open (the plan's "recording"). */
@Serializable
enum class ScouterStateName(val wire: String) {
    @SerialName("off_shift") OFF_SHIFT("off_shift"),
    @SerialName("available") AVAILABLE("available"),
    @SerialName("reporting") REPORTING("reporting"),
    @SerialName("verifying") VERIFYING("verifying"),
    @SerialName("en_route") EN_ROUTE("en_route"),
    @SerialName("on_job") ON_JOB("on_job"),
    @SerialName("unavailable") UNAVAILABLE("unavailable"),
}

/** A coarse fix, sent only when the org's verified `live_positions` is on (D1). */
@Serializable
data class StatePosition(val lat: Double, val lon: Double, val accM: Double? = null, val fixAt: String? = null)

/** `ScouterStateReport`: `PUT /devices/{id}/state`. Idempotent by [at]: an older or equal one changes nothing. */
@Serializable
data class ScouterStateReport(
    val state: ScouterStateName,
    val at: String,
    val reason: String? = null,
    val position: StatePosition? = null,
    val battery: Int? = null,
    val shiftId: String? = null,
    val sessionId: String? = null,
    val workOrderId: String? = null,
)

/**
 * `ScouterState`: where the server has the scouter now. [state] may differ from what was sent: the server keeps
 * a waiting check (`verifying`) or a job it set (`on_job`) over a phone's `available`. [applied] false: the
 * report's `at` was not newer than the last one stored.
 */
@Serializable
data class ScouterState(
    val state: ScouterStateName,
    val since: String,
    val applied: Boolean,
    val positionSource: String,
    val position: StatePosition? = null,
    val lastFixAt: String? = null,
    val battery: Int? = null,
    val sessionId: String? = null,
    val workOrderId: String? = null,
)

// ---- photos (plan 3.4, 14 T6.10) ----------------------------------------------------------------

/** `Photo`: what the server stored. [trailCheck]: whether the place matched this device's trail (`match`, `mismatch`, `no_trail`). */
@Serializable
data class StoredPhoto(
    val id: String,
    val flagId: String? = null,
    val sessionId: String? = null,
    val kind: String,
    val layer: String,
    val pairOf: String? = null,
    val sha256: String,
    val size: Long,
    val takenAt: String,
    val trailCheck: String,
)

/** One guide in the caller's manifest (T6.18): its current version's file, by hash and size. */
@Serializable
data class GuideEntry(
    val id: String,
    val title: String,
    val workFunctions: List<String> = emptyList(),
    val version: Int,
    val sha256: String,
    val size: Long,
    val contentType: String,
    val href: String? = null,
)

/** `getGuideManifest`: the caller's guides at their current versions, and an [etag] over the whole list. */
@Serializable
data class GuideManifest(val guides: List<GuideEntry>, val etag: String)

/** `enrolGuest`'s body (T6.35): a visiting worker redeems a mutual-aid code. No token: the code is the credential. */
@Serializable
data class GuestEnrolmentRequest(val code: String, val displayName: String, val company: String, val email: String? = null)

/**
 * `enrolGuest`'s answer: a storm guest account. [password] is one-time and shown only here; Keycloak asks for a
 * new one at the first sign-in. The account sees one territory and ends at [expiresAt].
 */
@Serializable
data class GuestAccount(
    val username: String,
    val password: String,
    val org: String,
    val userId: String,
    val expiresAt: String,
    val stormEventId: String,
    val territoryId: String,
    val workFunctions: List<String> = emptyList(),
    val crewId: String? = null,
    val passwordChangeRequired: Boolean = true,
) {
    override fun toString() = "GuestAccount(username=$username, org=$org, expiresAt=$expiresAt)"   // never the password
}

/** `getBriefing` (T6.35): what is around the day's work, each list nearest (or most severe) first. */
@Serializable
data class Briefing(
    val generatedAt: String,
    val radiusM: Double,
    val stormEvents: List<BriefingStorm> = emptyList(),
    /** Null: the caller isn't limited to territories. */
    val territories: List<BriefingTerritory>? = null,
    /** When a guest's (or any time-limited) access ends. */
    val accessEndsAt: String? = null,
    val workOrders: List<BriefingWorkOrder> = emptyList(),
    val hazards: List<BriefingHazard> = emptyList(),
    val criticalLoads: List<BriefingLoad> = emptyList(),
    val crewAlerts: List<BriefingAlert> = emptyList(),
)

@Serializable
data class BriefingStorm(val id: String, val name: String, val exercise: Boolean = false)

@Serializable
data class BriefingTerritory(val id: String, val name: String)

@Serializable
data class BriefingWorkOrder(val id: String, val status: String, val priority: Int, val etr: String? = null, val flagIds: List<String> = emptyList())

@Serializable
data class BriefingHazard(val id: String, val hazardType: String, val severity: String, val status: String, val point: GeoPoint, val distanceM: Double)

@Serializable
data class BriefingLoad(val id: String, val category: String, val name: String, val point: GeoPoint, val distanceM: Double)

@Serializable
data class BriefingAlert(val id: String, val alertType: String, val expiresAt: String, val point: GeoPoint, val distanceM: Double)

// ---- dispatch messages (Rscribe T7.16 server, T7.17 phone) ------------------------------------------------

/** `DispatchMessage.priority`: an urgent one may be said between reports ahead of other lines. */
@Serializable
enum class MessagePriority {
    @SerialName("normal") NORMAL,
    @SerialName("urgent") URGENT,
}

/** How a scouter acknowledged a message. */
@Serializable
enum class AckVia(val wire: String) {
    @SerialName("voice") VOICE("voice"),
    @SerialName("button") BUTTON("button"),
}

/** `MessageRefs`: what a message is about. */
@Serializable
data class MessageRefs(val flagId: String? = null, val reportId: String? = null, val workOrderId: String? = null)

/** `MessageReceiptTimes`: this scouter's receipt as the server holds it. */
@Serializable
data class MessageReceiptTimes(
    val deliveredAt: String? = null,
    val spokenAt: String? = null,
    val acknowledgedAt: String? = null,
    val ackVia: AckVia? = null,
    val reply: String? = null,
)

/** `InboxMessage`: a message to this scouter, with their own receipt. */
@Serializable
data class InboxMessage(
    val id: String,
    val createdAt: String,
    val fromName: String? = null,
    val crewName: String? = null,
    val text: String,
    val priority: MessagePriority = MessagePriority.NORMAL,
    val refs: MessageRefs = MessageRefs(),
    val expiresAt: String? = null,
    val receipt: MessageReceiptTimes? = null,
)

@Serializable
data class InboxCursor(val after: String)

/** `InboxPage`: oldest first; [next] names the cursor for the rest. */
@Serializable
data class InboxPage(val messages: List<InboxMessage>, val next: InboxCursor? = null)

/** `MessageReceiptPost`: each step is set once; a reply needs the acknowledgment (in this post or before). */
@Serializable
data class MessageReceiptPost(
    val deviceId: String,
    val deliveredAt: String? = null,
    val spokenAt: String? = null,
    val acknowledgedAt: String? = null,
    val ackVia: AckVia? = null,
    val reply: String? = null,
)

/** `MessageReceiptResult`: [applied] false when nothing new was noted (a retry). */
@Serializable
data class MessageReceiptResult(val messageId: String, val applied: Boolean, val receipt: MessageReceiptTimes)

/** `AssetFeature.properties`: one asset from the register (plan 1.2–1.4). [externalId] is what a report names. */
@Serializable
data class AssetProperties(
    val source: String,
    val externalId: String,
    val assetType: String,
    val name: String? = null,
    val parentId: String? = null,
    val attributes: JsonObject = JsonObject(emptyMap()),
    val retired: Boolean = false,
    val updatedAt: String? = null,
    val attribution: String? = null,
)

/** `AssetFeature`: GeoJSON, so [geometry] is any geometry type (a pole is a Point, a span a LineString), or null. */
@Serializable
data class AssetFeature(val id: String, val geometry: JsonObject? = null, val properties: AssetProperties)

/** `AssetPage`: [next] is the `after` of the next page; [attributions] are the credits to show with the list. */
@Serializable
data class AssetPage(
    val features: List<AssetFeature>,
    val next: String? = null,
    val attributions: List<String> = emptyList(),
)

// ---- the offline territory map (Rscribe T8.3) -------------------------------------------------------------

/** `TileLayers.basemap`: the appliance's PMTiles archive, [bytes] long. */
@Serializable
data class BasemapInfo(val href: String, val attribution: String, val bytes: Long)

/** `TileLayers`, the part the phone reads: whether a basemap is installed. */
@Serializable
data class TileLayers(val basemap: BasemapInfo? = null)

/** `PatrolZone`: [geometry] is a GeoJSON MultiPolygon. */
@Serializable
data class PatrolZone(
    val id: String,
    val version: Int,
    val stormEventId: String,
    val name: String,
    val geometry: JsonObject,
    val crewId: String? = null,
    val status: String,
)

@Serializable
data class PatrolZoneList(val zones: List<PatrolZone>)

/** One `getBasemap` answer the sink took: [append] when it continues the bytes already held (206). */
data class BasemapBody(val etag: String?, val append: Boolean)

/** `AppRelease` (Rscribe T8.11): a phone build the appliance offers to the in-app update check. */
@Serializable
data class AppRelease(
    @SerialName("version_code") val versionCode: Long,
    @SerialName("version_name") val versionName: String,
    val sha256: String,
    val size: Long,
    @SerialName("published_at") val publishedAt: String? = null,
    val notes: String? = null,
)
