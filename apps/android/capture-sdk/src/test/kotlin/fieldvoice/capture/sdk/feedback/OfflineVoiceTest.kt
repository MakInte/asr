package fieldvoice.capture.sdk.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflineVoiceTest {
    private fun v(
        name: String, lang: String = "en", country: String = "US", network: Boolean = false,
        notInstalled: Boolean = false, quality: Int = 400, latency: Int = 200,
    ) = VoiceInfo(name, lang, country, network, notInstalled, quality, latency)

    @Test fun `a network voice is never picked, however good`() {
        val pick = OfflineVoice.pick(listOf(v("en-us-x-net", network = true, quality = 500), v("en-us-x-local", quality = 300)))
        assertEquals("en-us-x-local", pick?.name)
    }

    @Test fun `no offline English voice means none`() {
        assertNull(OfflineVoice.pick(listOf(v("en-us-x-net", network = true), v("fr-fr-x-local", lang = "fr", country = "FR"))))
        assertNull(OfflineVoice.pick(emptyList()))
    }

    @Test fun `a voice whose data isn't downloaded doesn't count`() {
        assertNull(OfflineVoice.pick(listOf(v("en-us-x-local", notInstalled = true))))
    }

    @Test fun `US English first, then quality, then latency, then name`() {
        val voices = listOf(
            v("en-gb-x-local", country = "GB", quality = 500),
            v("en-us-x-b", quality = 400, latency = 300),
            v("en-us-x-a", quality = 400, latency = 300),
            v("en-us-x-fast", quality = 400, latency = 100),
            v("en-us-x-low", quality = 200, latency = 100),
        )
        assertEquals("en-us-x-fast", OfflineVoice.pick(voices)?.name)
        assertEquals("en-us-x-a", OfflineVoice.pick(voices.filter { it.name != "en-us-x-fast" })?.name)
        assertEquals("en-gb-x-local", OfflineVoice.pick(voices.filter { it.country == "GB" })?.name)
    }

    @Test fun `three letter language and country codes are understood`() {
        assertEquals("eng", OfflineVoice.pick(listOf(v("eng", lang = "eng", country = "USA")))?.name)
    }

    @Test fun `wire names round trip`() {
        VoiceSource.entries.forEach { assertEquals(it, VoiceSource.ofWire(it.wire)) }
        assertNull(VoiceSource.ofWire("cloud"))
    }
}
