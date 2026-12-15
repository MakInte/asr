package fieldvoice.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** RFC 8785 on the RFC's own vectors (T5.4); the API's `test_jcs.py` reads the same file. */
class JcsTest {
    private val vectors = Json.parseToJsonElement(
        File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"), "fixtures/jcs/rfc8785.json").readText(),
    ).jsonObject

    private fun double(hex: String) = java.lang.Double.longBitsToDouble(java.lang.Long.parseUnsignedLong(hex, 16))

    @Test
    fun `numbers print as ECMAScript does`() {
        val cases = vectors.getValue("numbers").jsonArray
        assertEquals(25, cases.size)
        for (c in cases) {
            val hex = c.jsonObject.getValue("ieee754").jsonPrimitive.content
            val expected = c.jsonObject.getValue("expected").jsonPrimitive.content
            assertEquals(expected, Jcs.number(double(hex)), hex)
            assertEquals("[$expected]", Jcs.canonicalize(JsonArray(listOf(JsonPrimitive(double(hex))))).decodeToString(), hex)
        }
    }

    @Test
    fun `NaN and Infinity are refused`() {
        for (hex in vectors.getValue("not_numbers").jsonArray) {
            assertFailsWith<IllegalArgumentException> { Jcs.number(double(hex.jsonPrimitive.content)) }
        }
    }

    @Test
    fun `the RFC's documents canonicalize to its output`() {
        for (d in vectors.getValue("documents").jsonArray) {
            val doc = d.jsonObject
            val input = Json.parseToJsonElement(doc.getValue("input").jsonPrimitive.content)
            assertEquals(doc.getValue("expected").jsonPrimitive.content, Jcs.canonicalize(input).decodeToString(), doc.getValue("name").jsonPrimitive.content)
        }
    }

    @Test
    fun `integers are doubles and keys sort by UTF-16 code units`() {
        val input = Json.parseToJsonElement("""{"b":1,"a":[true,null,9007199254740992,1000000000000000000000,-0.0,1.0],"😀":0,"￿":0}""")
        assertEquals(
            """{"a":[true,null,9007199254740992,1e+21,0,1],"b":1,"😀":0,"${"￿"}":0}""",
            Jcs.canonicalize(input).decodeToString(),
        )
    }
}
