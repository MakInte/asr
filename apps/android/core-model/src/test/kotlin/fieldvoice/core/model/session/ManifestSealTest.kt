package fieldvoice.core.model.session

import fieldvoice.core.model.Jcs
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Red team: the manifest's `seal` block, as the server's contract spells it. */
class ManifestSealTest {
    private val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val base = FieldVoiceJson.decodeFromString(
        SessionManifest.serializer(),
        dir.resolve("examples").walkTopDown().first { it.name == "manifest.json" }.readText(),
    )

    @Test fun `seq 1 writes prev_sha256 as an explicit null`() {
        val m = base.copy(seal = SessionManifest.Seal(1, null, 1_765_843_200_000))
        val seal = FieldVoiceJson.encodeToJsonElement(SessionManifest.serializer(), m).jsonObject["seal"]!!.jsonObject
        assertEquals(setOf("seq", "prev_sha256", "sealed_utc_ms"), seal.keys)
        assertEquals(JsonNull, seal["prev_sha256"])
        assertEquals("""{"prev_sha256":null,"sealed_utc_ms":1765843200000,"seq":1}""", Jcs.canonicalize(seal).decodeToString())
        assertEquals(m, FieldVoiceJson.decodeFromString(SessionManifest.serializer(), FieldVoiceJson.encodeToString(SessionManifest.serializer(), m)))
    }

    @Test fun `a later seq round-trips with its predecessor's digest`() {
        val m = base.copy(seal = SessionManifest.Seal(7, "ab".repeat(32), 1_765_843_200_000))
        val text = FieldVoiceJson.encodeToString(SessionManifest.serializer(), m)
        assertEquals(m.seal, FieldVoiceJson.decodeFromString(SessionManifest.serializer(), text).seal)
    }

    @Test fun `a manifest without seal (older builds) still decodes`() {
        assertNull(base.seal)
        val text = FieldVoiceJson.encodeToString(SessionManifest.serializer(), base)
        assertEquals(false, "\"seal\"" in text)
    }

    @Test fun `the block's rules hold`() {
        assertFailsWith<IllegalArgumentException> { SessionManifest.Seal(0, null, 1) }
        assertFailsWith<IllegalArgumentException> { SessionManifest.Seal(2, null, 1) }
        assertFailsWith<IllegalArgumentException> { SessionManifest.Seal(1, "ab".repeat(32), 1) }
        assertFailsWith<IllegalArgumentException> { SessionManifest.Seal(2, "AB".repeat(32), 1) }
    }
}
