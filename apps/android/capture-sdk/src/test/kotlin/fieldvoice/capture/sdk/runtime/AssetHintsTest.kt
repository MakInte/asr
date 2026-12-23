package fieldvoice.capture.sdk.runtime

import fieldvoice.wakeword.api.Keyword
import org.junit.Test
import kotlin.test.assertEquals

class AssetHintsTest {
    private var now = 0L
    private var assets = listOf("4417" to "pole", "TX-404" to "transformer", "???" to "pole")
    private val lookups = mutableListOf<Pair<Double, Double>>()
    private val heard = mutableListOf<List<Keyword>>()
    private val hints = AssetHints(
        near = { lat, lon, r, _ -> assertEquals(AssetHints.RADIUS_M, r); lookups += lat to lon; assets },
        listen = { heard += it },
        nowMs = { now },
    )
    private val m = 1.0 / 111_195.0

    @Test fun `the nearby assets are listened for, those that can't be said left out`() {
        hints.onPoint(40.0, -105.0)
        assertEquals(1, heard.size)
        assertEquals(listOf("pole 4417", "transformer TX404"), heard[0].map { it.phrase })
    }

    @Test fun `a lookup waits for travel or time, and an unchanged list isn't handed over again`() {
        hints.onPoint(40.0, -105.0)
        hints.onPoint(40.0 + 50 * m, -105.0)
        assertEquals(1, lookups.size, "50 m and no time: no lookup")
        hints.onPoint(40.0 + 150 * m, -105.0)
        assertEquals(2, lookups.size)
        assertEquals(1, heard.size, "same assets")
        now += AssetHints.EVERY_MS
        assets = listOf("4418" to "pole")
        hints.onPoint(40.0 + 150 * m, -105.0)
        assertEquals(3, lookups.size)
        assertEquals(listOf("pole 4418"), heard.last().map { it.phrase })
    }
}
