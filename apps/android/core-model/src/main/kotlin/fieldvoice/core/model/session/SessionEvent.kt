package fieldvoice.core.model.session

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull

/**
 * One line of events.jsonl (schemas/session-event.schema.json).
 *
 * On the wire the envelope and the body are one flat object. Unknown `type`s are kept as
 * [EventBody.Unknown] with their raw properties, so they survive a round trip; readers ignore them.
 */
@Serializable(with = SessionEventSerializer::class)
data class SessionEvent(
    val seq: Long,
    val tMonoNs: Long,
    val boot: Int,
    val body: EventBody,
    val tUtcMs: Long? = null,
    val v: Int = 1,
) {
    val type: String get() = body.wireType
}

private val ENVELOPE_KEYS = setOf("v", "seq", "t_mono_ns", "boot", "t_utc_ms", "type")

object SessionEventSerializer : KSerializer<SessionEvent> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("SessionEvent")

    override fun deserialize(decoder: Decoder): SessionEvent {
        val input = decoder as? JsonDecoder ?: error("SessionEvent is JSON only")
        val obj = input.decodeJsonElement().jsonObject
        val type = obj.getValue("type").jsonPrimitive.content
        val bodyObj = JsonObject(obj.filterKeys { it !in ENVELOPE_KEYS })
        val serializer = EventBody.serializerFor(type)
        val body = if (serializer == null) {
            EventBody.Unknown(type, bodyObj)
        } else {
            input.json.decodeFromJsonElement(serializer, bodyObj)
        }
        return SessionEvent(
            v = obj["v"]?.jsonPrimitive?.int ?: 1,
            seq = obj.getValue("seq").jsonPrimitive.long,
            tMonoNs = obj.getValue("t_mono_ns").jsonPrimitive.long,
            boot = obj.getValue("boot").jsonPrimitive.int,
            tUtcMs = obj["t_utc_ms"]?.jsonPrimitive?.longOrNull,
            body = body,
        )
    }

    override fun serialize(encoder: Encoder, value: SessionEvent) {
        val output = encoder as? JsonEncoder ?: error("SessionEvent is JSON only")
        val head = buildMap {
            put("v", JsonPrimitive(value.v))
            put("seq", JsonPrimitive(value.seq))
            put("t_mono_ns", JsonPrimitive(value.tMonoNs))
            put("boot", JsonPrimitive(value.boot))
            value.tUtcMs?.let { put("t_utc_ms", JsonPrimitive(it)) }
            put("type", JsonPrimitive(value.type))
        }
        val bodyObj = when (val b = value.body) {
            is EventBody.Unknown -> b.properties
            else -> output.json.encodeToJsonElement(EventBody.serializerFor(b.wireType)!!.cast(), b).jsonObject
        }
        output.encodeJsonElement(JsonObject(head + bodyObj))
    }

    @Suppress("UNCHECKED_CAST")
    private fun KSerializer<out EventBody>.cast() = this as KSerializer<EventBody>
}

/** Event bodies. Property names are camelCase here and snake_case on the wire. */
sealed interface EventBody {
    val wireType: String

    data class Unknown(override val wireType: String, val properties: JsonObject) : EventBody

    @Serializable data class SessionStart(
        val sessionId: String, val shiftId: String, val trigger: Trigger, val epoch: Int,
        val startFrame: Long, val preRollMs: Int, val purpose: SessionPurpose? = null,
    ) : EventBody { override val wireType get() = "session_start" }

    @Serializable data class ClockAnchor(
        val utcMs: Long, val tz: String, val reason: AnchorReason,
        val gnssUtcMs: Long? = null, val gnssFixMonoNs: Long? = null,
    ) : EventBody { override val wireType get() = "clock_anchor" }

    @Serializable data class AudioEpochStart(
        val epoch: Int, val sampleRate: Int, val source: AudioSource, val deviceType: DeviceType,
        val reason: EpochReason, val deviceName: String? = null,
    ) : EventBody { override val wireType get() = "audio_epoch" }

    @Serializable data class AudioAnchor(
        val epoch: Int, val framePos: Long, val readFrames: Long, val timebase: String,
    ) : EventBody { override val wireType get() = "audio_anchor" }

    @Serializable data class Wake(
        val engine: String, val modelId: String, val keywordId: String, val epoch: Int,
        val startFrame: Long, val endFrame: Long, val phrase: String? = null, val score: Double? = null,
        val ignored: WakeIgnored? = null,
    ) : EventBody { override val wireType get() = "wake" }

    @Serializable data class Button(
        val source: ButtonSource, val action: ButtonAction, val keycode: Int? = null,
    ) : EventBody { override val wireType get() = "button" }

    @Serializable data class PhraseSpan(
        val keywordId: String, val epoch: Int, val startFrame: Long, val endFrame: Long, val score: Double? = null,
    )

    @Serializable data class EndCandidate(
        val keywordId: String, val epoch: Int, val startFrame: Long, val endFrame: Long, val score: Double? = null,
    ) : EventBody { override val wireType get() = "end_candidate" }

    @Serializable data class EndRejected(
        val keywordId: String, val epoch: Int, val startFrame: Long, val endFrame: Long, val score: Double? = null,
    ) : EventBody { override val wireType get() = "end_rejected" }

    @Serializable data class End(
        val reason: EndReason, val epoch: Int, val endFrame: Long, val phrase: PhraseSpan? = null,
        val trailingSilenceMs: Int? = null,
    ) : EventBody { override val wireType get() = "end" }

    @Serializable data class Continue(
        val epoch: Int, val resumeFrame: Long, val gapMs: Int, val keywordId: String? = null,
    ) : EventBody { override val wireType get() = "continue" }

    @Serializable data class Cancel(val via: CancelVia, val keywordId: String? = null) : EventBody {
        override val wireType get() = "cancel"
    }

    @Serializable data class Vad(val speech: Boolean, val epoch: Int, val frame: Long, val prevDurMs: Int? = null) : EventBody {
        override val wireType get() = "vad"
    }

    @Serializable data class Command(
        val role: CommandRole, val keywordId: String, val context: CommandContext,
        val score: Double? = null, val slot: String? = null, val reportId: String? = null,
    ) : EventBody { override val wireType get() = "command" }

    @Serializable data class UrgentHint(val via: UrgentVia, val keywordId: String? = null) : EventBody {
        override val wireType get() = "urgent_hint"
    }

    /**
     * A voice command the phone heard (Rscribe T8.5): [command] with its [value] (an ETR's minutes, an asset's
     * id, an alert's type). One that ends the opening report (mark in progress, mark fixed, ETR) goes in the
     * shift log; take photo, an alert and an asset go in the report's own log, where the server reads an asset
     * as the phone's hint of what the report is about.
     */
    @Serializable data class VoiceCommand(
        val command: VoiceCommandName, val context: CommandContext,
        val keywordId: String? = null, val value: String? = null,
    ) : EventBody { override val wireType get() = "voice_command" }

    @Serializable data class Location(
        val lat: Double, val lon: Double, val provider: LocationProvider,
        val accM: Double? = null, val altM: Double? = null, val vAccM: Double? = null,
        val speedMps: Double? = null, val speedAccMps: Double? = null,
        val bearingDeg: Double? = null, val bearingAccDeg: Double? = null,
        val fixUtcMs: Long? = null, val cumDistM: Double? = null,
        val approximate: Boolean? = null, val mock: Boolean? = null, val mode: LocationMode? = null,
    ) : EventBody { override val wireType get() = "location" }

    @Serializable data class Heading(
        val azimuthMagDeg: Double, val source: HeadingSource, val accuracy: Int,
        val declinationDeg: Double? = null, val azimuthTrueDeg: Double? = null,
        val pitchDeg: Double? = null, val rollDeg: Double? = null,
    ) : EventBody { override val wireType get() = "heading" }

    @Serializable data class Activity(
        val activity: ActivityKind, val transition: ActivityTransition, val source: ActivitySource? = null,
    ) : EventBody { override val wireType get() = "activity" }

    @Serializable data class RouteChange(
        val from: String, val to: String, val reason: RouteReason, val latencyMs: Int? = null,
    ) : EventBody { override val wireType get() = "route_change" }

    @Serializable data class Gap(val epoch: Int, val startFrame: Long, val cause: GapCause, val endFrame: Long? = null) : EventBody {
        override val wireType get() = "gap"
    }

    @Serializable data class MicState(val silenced: Boolean, val cause: MicCause) : EventBody {
        override val wireType get() = "mic_state"
    }

    @Serializable data class State(val from: String, val to: String, val event: String? = null, val reason: String? = null) : EventBody {
        override val wireType get() = "state"
    }

    @Serializable data class Chunk(
        val chunkSeq: Int, val epoch: Int, val startFrame: Long, val frames: Long, val sha256: String? = null,
    ) : EventBody { override val wireType get() = "chunk" }

    @Serializable data class Battery(val pct: Int, val charging: Boolean, val powerSave: Boolean? = null, val tempC: Double? = null) : EventBody {
        override val wireType get() = "battery"
    }

    @Serializable data class Network(
        val online: Boolean, val transport: Transport? = null, val metered: Boolean? = null, val airplane: Boolean? = null,
    ) : EventBody { override val wireType get() = "network" }

    @Serializable data class Thermal(val status: ThermalStatus) : EventBody { override val wireType get() = "thermal" }

    @Serializable data class ClockChange(val kind: ClockChangeKind, val oldTz: String? = null, val newTz: String? = null) : EventBody {
        override val wireType get() = "clock_change"
    }

    @Serializable data class Error(val code: String, val detail: String? = null) : EventBody {
        init { require(detail == null || detail.length <= 500) { "detail is capped at 500 chars" } }
        override val wireType get() = "error"
    }

    companion object {
        private val serializers: Map<String, KSerializer<out EventBody>> = mapOf(
            "session_start" to SessionStart.serializer(),
            "clock_anchor" to ClockAnchor.serializer(),
            "audio_epoch" to AudioEpochStart.serializer(),
            "audio_anchor" to AudioAnchor.serializer(),
            "wake" to Wake.serializer(),
            "button" to Button.serializer(),
            "end_candidate" to EndCandidate.serializer(),
            "end_rejected" to EndRejected.serializer(),
            "end" to End.serializer(),
            "continue" to Continue.serializer(),
            "cancel" to Cancel.serializer(),
            "vad" to Vad.serializer(),
            "command" to Command.serializer(),
            "urgent_hint" to UrgentHint.serializer(),
            "voice_command" to VoiceCommand.serializer(),
            "location" to Location.serializer(),
            "heading" to Heading.serializer(),
            "activity" to Activity.serializer(),
            "route_change" to RouteChange.serializer(),
            "gap" to Gap.serializer(),
            "mic_state" to MicState.serializer(),
            "state" to State.serializer(),
            "chunk" to Chunk.serializer(),
            "battery" to Battery.serializer(),
            "network" to Network.serializer(),
            "thermal" to Thermal.serializer(),
            "clock_change" to ClockChange.serializer(),
            "error" to Error.serializer(),
        )
        val knownTypes: Set<String> get() = serializers.keys
        fun serializerFor(type: String): KSerializer<out EventBody>? = serializers[type]
    }
}

// ---- enums (wire values are the @SerialName) ---------------------------------------------------

@Serializable enum class Trigger {
    @SerialName("app_button") APP_BUTTON, @SerialName("notification") NOTIFICATION, @SerialName("widget") WIDGET,
    @SerialName("tile") TILE, @SerialName("media_button") MEDIA_BUTTON, @SerialName("wake_word") WAKE_WORD,
    @SerialName("voice_command") VOICE_COMMAND, @SerialName("system") SYSTEM,
}
@Serializable enum class SessionPurpose { @SerialName("report") REPORT, @SerialName("slot_answer") SLOT_ANSWER }
@Serializable enum class AnchorReason {
    @SerialName("periodic") PERIODIC, @SerialName("state") STATE, @SerialName("clock_change") CLOCK_CHANGE,
    @SerialName("session_open") SESSION_OPEN, @SerialName("session_close") SESSION_CLOSE,
}
@Serializable enum class AudioSource { @SerialName("voice_recognition") VOICE_RECOGNITION, @SerialName("unprocessed") UNPROCESSED, @SerialName("mic") MIC }
@Serializable enum class DeviceType {
    @SerialName("builtin") BUILTIN, @SerialName("wired") WIRED, @SerialName("usb") USB, @SerialName("bt_sco") BT_SCO,
    @SerialName("ble_headset") BLE_HEADSET, @SerialName("unknown") UNKNOWN,
}
@Serializable enum class EpochReason {
    @SerialName("shift_start") SHIFT_START, @SerialName("resume") RESUME, @SerialName("route") ROUTE,
    @SerialName("read_error") READ_ERROR, @SerialName("manual") MANUAL,
}
@Serializable enum class WakeIgnored { @SerialName("refractory") REFRACTORY, @SerialName("blocked") BLOCKED }
@Serializable enum class ButtonSource {
    @SerialName("app") APP, @SerialName("notification") NOTIFICATION, @SerialName("widget") WIDGET, @SerialName("tile") TILE,
    @SerialName("media_button") MEDIA_BUTTON, @SerialName("headset_hook") HEADSET_HOOK,
}
@Serializable enum class ButtonAction {
    @SerialName("record") RECORD, @SerialName("stop") STOP, @SerialName("discard") DISCARD, @SerialName("pause") PAUSE,
    @SerialName("resume") RESUME, @SerialName("urgent") URGENT, @SerialName("undo_discard") UNDO_DISCARD,
}
@Serializable enum class EndReason {
    @SerialName("end_phrase") END_PHRASE, @SerialName("silence_timeout") SILENCE_TIMEOUT, @SerialName("max_duration") MAX_DURATION,
    @SerialName("button") BUTTON, @SerialName("cancelled") CANCELLED, @SerialName("phone_call") PHONE_CALL,
    @SerialName("mic_lost") MIC_LOST, @SerialName("storage") STORAGE, @SerialName("battery") BATTERY,
    @SerialName("thermal") THERMAL, @SerialName("pause") PAUSE, @SerialName("shift_stop") SHIFT_STOP,
    @SerialName("process_death") PROCESS_DEATH,
}
@Serializable enum class CancelVia { @SerialName("phrase") PHRASE, @SerialName("button") BUTTON, @SerialName("notification") NOTIFICATION }
@Serializable enum class CommandRole {
    @SerialName("confirm") CONFIRM, @SerialName("change") CHANGE, @SerialName("cancel") CANCEL, @SerialName("repeat") REPEAT,
    @SerialName("later") LATER, @SerialName("details") DETAILS, @SerialName("continue") CONTINUE, @SerialName("pause") PAUSE,
}
@Serializable enum class CommandContext { @SerialName("review") REVIEW, @SerialName("recording") RECORDING, @SerialName("closing") CLOSING, @SerialName("idle") IDLE }
@Serializable enum class VoiceCommandName {
    @SerialName("mark_in_progress") MARK_IN_PROGRESS, @SerialName("mark_fixed") MARK_FIXED, @SerialName("etr") ETR,
    @SerialName("take_photo") TAKE_PHOTO, @SerialName("road_blocked") ROAD_BLOCKED, @SerialName("flooding") FLOODING,
    @SerialName("asset") ASSET,
}
@Serializable enum class UrgentVia { @SerialName("keyword") KEYWORD, @SerialName("button") BUTTON, @SerialName("report_type") REPORT_TYPE }
@Serializable enum class LocationProvider { @SerialName("fused") FUSED, @SerialName("gps") GPS, @SerialName("network") NETWORK, @SerialName("unknown") UNKNOWN }
@Serializable enum class LocationMode { @SerialName("idle") IDLE, @SerialName("recording") RECORDING }
@Serializable enum class HeadingSource { @SerialName("rotation_vector") ROTATION_VECTOR, @SerialName("geomagnetic_rotation_vector") GEOMAGNETIC_ROTATION_VECTOR }
@Serializable enum class ActivityKind {
    @SerialName("in_vehicle") IN_VEHICLE, @SerialName("on_bicycle") ON_BICYCLE, @SerialName("running") RUNNING,
    @SerialName("still") STILL, @SerialName("walking") WALKING,
}
@Serializable enum class ActivityTransition { @SerialName("enter") ENTER, @SerialName("exit") EXIT }
@Serializable enum class ActivitySource { @SerialName("transition_api") TRANSITION_API, @SerialName("speed_fallback") SPEED_FALLBACK }
@Serializable enum class RouteReason {
    @SerialName("device_added") DEVICE_ADDED, @SerialName("device_removed") DEVICE_REMOVED,
    @SerialName("routing_callback") ROUTING_CALLBACK, @SerialName("requested") REQUESTED,
    @SerialName("route_failed") ROUTE_FAILED, @SerialName("repinned_builtin") REPINNED_BUILTIN,
}
@Serializable enum class GapCause {
    @SerialName("overrun") OVERRUN, @SerialName("silenced") SILENCED, @SerialName("zero") ZERO,
    @SerialName("read_error") READ_ERROR, @SerialName("route") ROUTE, @SerialName("process_death") PROCESS_DEATH,
}
@Serializable enum class MicCause { @SerialName("client_silenced") CLIENT_SILENCED, @SerialName("zero_run") ZERO_RUN, @SerialName("call") CALL, @SerialName("permission") PERMISSION }
@Serializable enum class Transport {
    @SerialName("wifi") WIFI, @SerialName("cellular") CELLULAR, @SerialName("ethernet") ETHERNET, @SerialName("vpn") VPN, @SerialName("none") NONE,
}
@Serializable enum class ThermalStatus {
    @SerialName("none") NONE, @SerialName("light") LIGHT, @SerialName("moderate") MODERATE, @SerialName("severe") SEVERE,
    @SerialName("critical") CRITICAL, @SerialName("emergency") EMERGENCY, @SerialName("shutdown") SHUTDOWN,
}
@Serializable enum class ClockChangeKind { @SerialName("time_set") TIME_SET, @SerialName("timezone") TIMEZONE }
