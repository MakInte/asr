package fieldvoice.core.assets

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssetIdsTest {
    @Test fun `ids compare without punctuation or case`() {
        assertEquals("P1001", AssetIds.normalize("p-1001"))
        assertEquals("TX404", AssetIds.normalize(" tx 404 "))
    }

    // The same cases as services/api tests for id_candidates, so the phone and the verifier agree.
    @Test fun `spoken digits join into one id`() {
        assertTrue("4417" in AssetIds.candidates("pole four four one seven"))
        assertTrue("1001" in AssetIds.candidates("pole one zero zero one"))
        assertTrue("1001" in AssetIds.candidates("one oh oh one"))
    }

    @Test fun `spelled letters become the prefix`() {
        val c = AssetIds.candidates("p one zero zero one")
        assertTrue("P1001" in c)
        assertTrue("1001" in c)
        assertTrue("TX404" in AssetIds.candidates("t x four oh four"))
    }

    @Test fun `written ids count as written`() {
        assertTrue("P1001" in AssetIds.candidates("pole P-1001 is leaning"))
        assertTrue("4417" in AssetIds.candidates("pole 4417"))
    }

    @Test fun `a spoken ten is not a digit run`() {
        val c = AssetIds.candidates("pole ten oh one")
        assertFalse("1001" in c || "P1001" in c, "the verifier flags it for review, so the picker doesn't guess")
    }

    @Test fun `a lone digit is not an id`() {
        assertEquals(emptySet(), AssetIds.candidates("one pole down"))
    }

    @Test fun `typed or spoken text picks out the asset`() {
        assertTrue(AssetIds.matches("P-4417", "pole four four one seven"))
        assertTrue(AssetIds.matches("P-4417", "p4417"))
        assertTrue(AssetIds.matches("P-4417", "44"), "a prefix keeps it in the list while typing")
        assertTrue(AssetIds.matches("P-4417", "P-44"))
        assertTrue(AssetIds.matches("P-4417", ""), "nothing typed: everything nearby")
        assertFalse(AssetIds.matches("P-4417", "4418"))
        assertFalse(AssetIds.matches("P-4417", "pole five"))
        assertFalse(AssetIds.matches("", "4417"))
    }
}
