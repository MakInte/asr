package fieldvoice.core.map

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One point the map screen draws from the app's own data: a fault, a crew alert, the scouter. */
data class MapMarker(val id: String, val lat: Double, val lon: Double, val icon: String? = null)

/** GeoJSON for the offline style's live sources ([OfflineStyle.SOURCE_FAULTS] and the rest). */
object MapFeatures {
    fun points(markers: List<MapMarker>): String = buildJsonObject {
        put("type", "FeatureCollection")
        putJsonArray("features") {
            markers.forEach { m ->
                addJsonObject {
                    put("type", "Feature")
                    put("id", m.id)
                    putJsonObject("geometry") {
                        put("type", "Point")
                        putJsonArray("coordinates") { add(m.lon); add(m.lat) }
                    }
                    putJsonObject("properties") {
                        put("id", m.id)
                        m.icon?.let { put(OfflineStyle.PROP_ICON, it) }
                    }
                }
            }
        }
    }.toString()

    private fun kotlinx.serialization.json.JsonArrayBuilder.add(d: Double) = add(kotlinx.serialization.json.JsonPrimitive(d))
}
