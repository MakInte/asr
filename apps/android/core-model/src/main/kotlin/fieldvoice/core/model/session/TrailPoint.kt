package fieldvoice.core.model.session

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One line of trail.jsonl (schemas/trail-point.schema.json): a location fix on the session clock. */
@Serializable
data class TrailPoint(
    val tMonoNs: Long,
    val boot: Int,
    val tier: TrailTier,
    val lat: Double,
    val lon: Double,
    val provider: LocationProvider,
    val accM: Double? = null,
    val altM: Double? = null,
    val vAccM: Double? = null,
    val speedMps: Double? = null,
    val speedAccMps: Double? = null,
    val bearingDeg: Double? = null,
    val bearingAccDeg: Double? = null,
    val fixUtcMs: Long? = null,
    val cumDistM: Double? = null,
    val approximate: Boolean? = null,
    val mock: Boolean? = null,
    val mode: LocationMode? = null,
)

@Serializable enum class TrailTier { @SerialName("raw") RAW, @SerialName("thinned") THINNED }
