package fieldvoice.sync.photos

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class PhotoManifestTest {
    private fun manifest(kind: PhotoKind = PhotoKind.BEFORE, flag: String? = "flt_" + "a".repeat(32), session: String? = null, pair: String? = null) =
        PhotoManifest("01JF3Z8Q4K7M2N5P8R1S3T6V9W", "00000000-0000-4000-8000-000000000001", "f".repeat(64), 10, PhotoManifest.JPEG,
            1_766_318_400_000, 41.0, -87.5, null, kind, flagId = flag, sessionId = session, pairOf = pair)

    @Test fun `the JCS bytes sort members, drop absent ones and write whole numbers without a fraction`() {
        // What the server rebuilds with json.loads + jcs: the signature is over exactly these bytes.
        assertEquals(
            """{"content_type":"image/jpeg","device_id":"00000000-0000-4000-8000-000000000001","flag_id":"flt_${"a".repeat(32)}",""" +
                """"kind":"before","lat":41,"layer":"photo","lon":-87.5,"photo_id":"01JF3Z8Q4K7M2N5P8R1S3T6V9W",""" +
                """"sha256":"${"f".repeat(64)}","size":10,"taken_at_utc_ms":1766318400000,"v":1}""",
            manifest().jcs().decodeToString(),
        )
    }

    @Test fun `the header is base64url without padding of the JCS bytes`() {
        val h = manifest().header()
        assertFalse('=' in h || '+' in h || '/' in h)
        assertEquals(manifest().jcs().decodeToString(), Base64.getUrlDecoder().decode(h).decodeToString())
        assertEquals(setOf("v", "photo_id", "device_id", "sha256", "size", "content_type", "taken_at_utc_ms", "lat", "lon", "kind", "layer", "flag_id"),
            Json.parseToJsonElement(Base64.getUrlDecoder().decode(h).decodeToString()).jsonObject.keys)
    }

    @Test fun `a photo belongs to something, and only an after photo pairs`() {
        assertFailsWith<IllegalArgumentException> { manifest(flag = null) }
        manifest(flag = null, session = "01JF3Z8Q4K7M2N5P8R1S3T6V9X")
        assertFailsWith<IllegalArgumentException> { manifest(kind = PhotoKind.BEFORE, pair = "01JF3Z8Q4K7M2N5P8R1S3T6V9X") }
        manifest(kind = PhotoKind.AFTER, pair = "01JF3Z8Q4K7M2N5P8R1S3T6V9X")
    }

    @Test fun `a drawing is a PNG over a named photo, and never pairs`() {
        val photo = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"
        val d = PhotoManifest("01JF3Z8Q4K7M2N5P8R1S3T6V9X", "00000000-0000-4000-8000-000000000001", "f".repeat(64), 10, PhotoManifest.PNG,
            1_766_318_400_000, 41.0, -87.5, null, PhotoKind.AFTER, flagId = "flt_" + "a".repeat(32),
            layer = PhotoLayer.DRAWING, drawingOf = photo)
        assertEquals("drawing", d.json()["layer"]!!.jsonPrimitive.content)
        assertEquals(photo, d.json()["drawing_of"]!!.jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> { d.copy(drawingOf = null) }
        assertFailsWith<IllegalArgumentException> { d.copy(contentType = PhotoManifest.JPEG) }
        assertFailsWith<IllegalArgumentException> { d.copy(pairOf = photo) }
        assertFailsWith<IllegalArgumentException> { manifest().copy(drawingOf = photo) }
    }
}
