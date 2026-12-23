package fieldvoice.core.map

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The MapLibre style of the offline map (T8.3), written to a file next to the basemap so MapLibre reads it
 * with no network. The basemap is the appliance's PMTiles archive in the Protomaps basemap schema
 * (layers earth, landuse, water, roads, boundaries, buildings; each feature's `kind`).
 *
 * No labels: text needs glyph files, and the phone has no font server; place names aren't what a
 * scouter steers by, and nothing here fetches from outside. Markers are icons the app draws itself
 * ([ICON_FAULT_OPEN] and the rest), so faults and alerts differ in shape as well as colour (colour-blind safe).
 *
 * Two forms: [basemap] for the small review maps (tiles only, nothing else drawn by MapLibre), and
 * [territory] for the map screen, which adds the crew's patrol zones, the register's assets and the
 * live sources the app fills: [SOURCE_FAULTS], [SOURCE_ALERTS], [SOURCE_ME].
 */
object OfflineStyle {
    const val SOURCE_BASEMAP = "basemap"
    const val SOURCE_ZONES = "zones"
    const val SOURCE_ASSETS = "assets"
    const val SOURCE_FAULTS = "faults"
    const val SOURCE_ALERTS = "alerts"
    const val SOURCE_ME = "me"

    /** The fault feature property naming its icon. */
    const val PROP_ICON = "icon"
    const val ICON_FAULT_OPEN = "fault-open"
    const val ICON_FAULT_FIXED = "fault-fixed"
    const val ICON_ALERT = "crew-alert"
    /** A pin the scouter dropped with a long-press (T8.4), not yet filed: drawn in the faults source. */
    const val ICON_PIN = "fault-pin"
    /** The scouter: a ring with a dot (T8.4), so it is never taken for a fixed fault's circle. */
    const val ICON_ME = "me"

    /** Assets show from this zoom: below it a territory's poles are a grey smear. */
    const val ASSET_MIN_ZOOM = 13

    /** The colours of one look. Strings MapLibre reads (`#rrggbb`). */
    data class Palette(
        val background: String, val earth: String, val green: String, val water: String,
        val road: String, val majorRoad: String, val highway: String, val casing: String,
        val boundary: String, val building: String, val asset: String, val assetEdge: String,
        val zone: String, val me: String, val meEdge: String,
    )

    val LIGHT = Palette(
        background = "#e8e4dc", earth = "#f4f1ea", green = "#d3e5c7", water = "#a9cbe6",
        road = "#ffffff", majorRoad = "#fbe3a7", highway = "#f6c26b", casing = "#c9c2b4",
        boundary = "#9a8fa8", building = "#ddd6cb", asset = "#4a4a4a", assetEdge = "#ffffff",
        zone = "#1f5fbf", me = "#1f5fbf", meEdge = "#ffffff",
    )

    val DARK = Palette(
        background = "#101418", earth = "#1b2026", green = "#1f2e22", water = "#0e2a40",
        road = "#3a4148", majorRoad = "#5a5340", highway = "#7a6430", casing = "#0b0e11",
        boundary = "#6d6480", building = "#262c33", asset = "#d7d7d7", assetEdge = "#101418",
        zone = "#7fb0ff", me = "#7fb0ff", meEdge = "#101418",
    )

    /** The Android `file://` URI of a file path, as MapLibre wants it (`file:///data/...`). */
    fun fileUri(path: String): String = "file://" + (if (path.startsWith("/")) path else "/$path")

    /** The tiles alone, for maps that draw their own geometry over them. */
    fun basemap(basemapPath: String, attribution: String, palette: Palette = LIGHT): String =
        style(basemapPath, attribution, palette, overlays = null)

    /**
     * The map screen's style. [assetsPath] and [zonesPath] are GeoJSON files (a FeatureCollection each);
     * null leaves that overlay out. [assetAttribution] is credited with the basemap's (ODbL for OSM assets).
     */
    fun territory(
        basemapPath: String,
        attribution: String,
        assetsPath: String?,
        zonesPath: String?,
        assetAttribution: List<String> = emptyList(),
        palette: Palette = LIGHT,
    ): String = style(basemapPath, attribution, palette, Overlays(assetsPath, zonesPath, assetAttribution))

    private class Overlays(val assets: String?, val zones: String?, val assetAttribution: List<String>)

    private fun style(basemapPath: String, attribution: String, p: Palette, overlays: Overlays?): String = buildJsonObject {
        put("version", 8)
        put("name", "Rscribe offline")
        putJsonObject("sources") {
            putJsonObject(SOURCE_BASEMAP) {
                put("type", "vector")
                put("url", "pmtiles://" + fileUri(basemapPath))
                put("attribution", attribution)
            }
            if (overlays != null) {
                overlays.zones?.let { put(SOURCE_ZONES, geojson(fileUri(it), null)) }
                overlays.assets?.let { put(SOURCE_ASSETS, geojson(fileUri(it), overlays.assetAttribution.joinToString(" · ").ifEmpty { null })) }
                put(SOURCE_FAULTS, geojson(EMPTY, null))
                put(SOURCE_ALERTS, geojson(EMPTY, null))
                put(SOURCE_ME, geojson(EMPTY, null))
            }
        }
        put("layers", buildJsonArray {
            basemapLayers(p).forEach { add(it) }
            if (overlays != null) overlayLayers(p, overlays).forEach { add(it) }
        })
    }.toString()

    private val EMPTY = buildJsonObject { put("type", "FeatureCollection"); putJsonArray("features") {} }

    private fun geojson(data: Any, attribution: String?) = buildJsonObject {
        put("type", "geojson")
        when (data) {
            is String -> put("data", data)
            is JsonElement -> put("data", data)
        }
        attribution?.let { put("attribution", it) }
    }

    private fun layer(id: String, type: String, source: String? = SOURCE_BASEMAP, sourceLayer: String? = null, minzoom: Int? = null,
                      filter: JsonElement? = null, paint: JsonObject? = null, layout: JsonObject? = null) = buildJsonObject {
        put("id", id)
        put("type", type)
        source?.let { put("source", it) }
        sourceLayer?.let { put("source-layer", it) }
        minzoom?.let { put("minzoom", it) }
        filter?.let { put("filter", it) }
        paint?.let { put("paint", it) }
        layout?.let { put("layout", it) }
    }

    /** `["in", ["get", "kind"], ["literal", [...]]]` */
    private fun kindIn(vararg kinds: String) = buildJsonArray {
        add("in"); addJsonArray { add("get"); add("kind") }; addJsonArray { add("literal"); addJsonArray { kinds.forEach { add(it) } } }
    }

    private fun kindIs(kind: String) = buildJsonArray { add("=="); addJsonArray { add("get"); add("kind") }; add(kind) }

    private fun geometryIs(vararg types: String) = buildJsonArray {
        add("in"); addJsonArray { add("geometry-type") }; addJsonArray { add("literal"); addJsonArray { types.forEach { add(it) } } }
    }

    /** Line width growing with zoom: `["interpolate", ["exponential", 1.6], ["zoom"], z0, w0, ...]`. */
    private fun width(vararg stops: Pair<Int, Double>) = buildJsonArray {
        add("interpolate"); addJsonArray { add("exponential"); add(1.6) }; addJsonArray { add("zoom") }
        stops.forEach { (z, w) -> add(z); add(w) }
    }

    private fun paint(vararg kv: Pair<String, Any>) = buildJsonObject {
        kv.forEach { (k, v) ->
            when (v) {
                is String -> put(k, v)
                is Number -> put(k, v)
                is Boolean -> put(k, v)
                is JsonElement -> put(k, v)
                else -> error("unsupported paint value $v")
            }
        }
    }

    private fun basemapLayers(p: Palette): List<JsonObject> {
        val roads = listOf(
            Triple("other", p.road, width(14 to 0.5, 20 to 6.0)),
            Triple("minor_road", p.road, width(12 to 0.5, 20 to 14.0)),
            Triple("major_road", p.majorRoad, width(7 to 0.5, 20 to 20.0)),
            Triple("highway", p.highway, width(5 to 0.8, 20 to 24.0)),
        )
        return buildList {
            add(layer("background", "background", source = null, paint = paint("background-color" to p.background)))
            add(layer("earth", "fill", sourceLayer = "earth", paint = paint("fill-color" to p.earth)))
            add(layer("green", "fill", sourceLayer = "landuse",
                filter = kindIn("park", "forest", "wood", "nature_reserve", "grass", "golf_course", "cemetery"),
                paint = paint("fill-color" to p.green)))
            add(layer("water", "fill", sourceLayer = "water", paint = paint("fill-color" to p.water)))
            add(layer("buildings", "fill", sourceLayer = "buildings", minzoom = 14, paint = paint("fill-color" to p.building)))
            add(layer("boundaries", "line", sourceLayer = "boundaries",
                paint = paint("line-color" to p.boundary, "line-width" to 1.2, "line-dasharray" to buildJsonArray { add(3); add(2) })))
            roads.forEach { (kind, _, w) ->
                add(layer("road-$kind-casing", "line", sourceLayer = "roads", minzoom = if (kind == "other") 14 else null,
                    filter = kindIs(kind), paint = paint("line-color" to p.casing, "line-width" to w, "line-gap-width" to 0.0),
                    layout = paint("line-cap" to "round", "line-join" to "round")))
            }
            roads.forEach { (kind, colour, w) ->
                add(layer("road-$kind", "line", sourceLayer = "roads", minzoom = if (kind == "other") 14 else null,
                    filter = kindIs(kind), paint = paint("line-color" to colour, "line-width" to scaled(w, 0.75)),
                    layout = paint("line-cap" to "round", "line-join" to "round")))
            }
        }
    }

    /** The same interpolation with every width times [f] (the fill inside its casing). */
    private fun scaled(w: JsonArray, f: Double) = JsonArray(w.mapIndexed { i, e ->
        if (i >= 3 && i % 2 == 0 && e is JsonPrimitive) JsonPrimitive(e.content.toDouble() * f) else e
    })

    private fun overlayLayers(p: Palette, o: Overlays): List<JsonObject> = buildList {
        if (o.zones != null) {
            add(layer("zone-fill", "fill", source = SOURCE_ZONES, paint = paint("fill-color" to p.zone, "fill-opacity" to 0.10)))
            add(layer("zone-line", "line", source = SOURCE_ZONES,
                paint = paint("line-color" to p.zone, "line-width" to 3.0, "line-dasharray" to buildJsonArray { add(2); add(1) })))
        }
        if (o.assets != null) {
            add(layer("asset-lines", "line", source = SOURCE_ASSETS, minzoom = ASSET_MIN_ZOOM, filter = geometryIs("LineString", "MultiLineString"),
                paint = paint("line-color" to p.asset, "line-width" to 1.5, "line-opacity" to 0.7)))
            add(layer("asset-points", "circle", source = SOURCE_ASSETS, minzoom = ASSET_MIN_ZOOM, filter = geometryIs("Point", "MultiPoint"),
                paint = paint("circle-color" to p.asset, "circle-radius" to width(13 to 2.0, 18 to 5.0),
                    "circle-stroke-color" to p.assetEdge, "circle-stroke-width" to 1.0)))
        }
        val icon = { name: JsonElement ->
            paint("icon-image" to name, "icon-allow-overlap" to true, "icon-ignore-placement" to true)
        }
        add(layer("crew-alerts", "symbol", source = SOURCE_ALERTS, layout = icon(JsonPrimitive(ICON_ALERT))))
        add(layer("faults", "symbol", source = SOURCE_FAULTS, layout = icon(buildJsonArray { add("get"); add(PROP_ICON) })))
        // The app draws the ring in the palette's me and meEdge colours.
        add(layer("me", "symbol", source = SOURCE_ME, layout = icon(JsonPrimitive(ICON_ME))))
    }
}
