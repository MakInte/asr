package fieldvoice.sync.photos

import fieldvoice.core.model.Jcs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.Base64

/** What a photo is for (the server's `kind`): an after photo is what "Mark fixed" needs (APP-PHO-4). */
enum class PhotoKind(val wire: String) { BEFORE("before"), AFTER("after"), DURING("during") }

/** A photo, or a drawing: a transparent PNG of marks laid over a photo, which is kept as taken (T6.11). */
enum class PhotoLayer(val wire: String) { PHOTO("photo"), DRAWING("drawing") }

/**
 * What the phone signs for a photo (plan 3.4, schemas/openapi.yaml `PhotoManifest`). The server checks the
 * bytes against [sha256] and [size] and takes time and place from here, never from EXIF. A photo belongs
 * to a fault ([flagId]), a Session ([sessionId]) or both.
 */
data class PhotoManifest(
    val photoId: String,
    val deviceId: String,
    val sha256: String,
    val size: Long,
    val contentType: String,
    val takenAtUtcMs: Long,
    val lat: Double,
    val lon: Double,
    val accM: Double?,
    val kind: PhotoKind,
    val flagId: String? = null,
    val sessionId: String? = null,
    val pairOf: String? = null,
    val layer: PhotoLayer = PhotoLayer.PHOTO,
    /** The photo a drawing is on. */
    val drawingOf: String? = null,
) {
    init {
        require(flagId != null || sessionId != null) { "a photo belongs to a fault, a Session or both" }
        require(pairOf == null || (kind == PhotoKind.AFTER && layer == PhotoLayer.PHOTO)) { "only an after photo pairs with a before photo" }
        require((layer == PhotoLayer.DRAWING) == (drawingOf != null)) { "a drawing names its photo, and only a drawing does" }
        require(layer == PhotoLayer.PHOTO || contentType == PNG) { "a drawing is a PNG" }
    }

    /** The JSON the server reads; absent members are left out rather than sent as null. */
    fun json(): JsonObject = buildJsonObject {
        put("v", 1)
        put("photo_id", photoId)
        put("device_id", deviceId)
        put("sha256", sha256)
        put("size", size)
        put("content_type", contentType)
        put("taken_at_utc_ms", takenAtUtcMs)
        put("lat", lat)
        put("lon", lon)
        accM?.let { put("acc_m", it) }
        put("kind", kind.wire)
        put("layer", layer.wire)
        flagId?.let { put("flag_id", it) }
        sessionId?.let { put("session_id", it) }
        pairOf?.let { put("pair_of", it) }
        drawingOf?.let { put("drawing_of", it) }
    }

    /** RFC 8785 bytes: what is signed, and what the `Photo-Manifest` header carries (base64url). */
    fun jcs(): ByteArray = Jcs.canonicalize(json())

    fun header(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(jcs())

    companion object {
        const val JPEG = "image/jpeg"
        const val PNG = "image/png"

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
