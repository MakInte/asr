package fieldvoice.core.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * RFC 8785 JSON Canonicalization Scheme (T5.4). The phone signs the manifest's JCS bytes and the server
 * hashes and verifies the same bytes (`fieldvoice_api.digest.jcs`), so both must agree to the byte: both are
 * tested on the RFC's vectors in `schemas/fixtures/jcs/rfc8785.json`.
 *
 * - Object members sorted by their names' UTF-16 code units (Kotlin's `String.compareTo`), no whitespace.
 * - Strings escape only `"`, `\` and controls below U+0020 (`\b \t \n \f \r` short, others `\u00xx`).
 * - Numbers are IEEE 754 doubles printed as ECMAScript's `Number.prototype.toString` does.
 */
object Jcs {
    fun canonicalize(element: JsonElement): ByteArray = StringBuilder().also { write(element, it) }.toString().encodeToByteArray()

    private fun write(e: JsonElement, out: StringBuilder) {
        when (e) {
            JsonNull -> out.append("null")
            is JsonObject -> {
                out.append('{')
                e.keys.sorted().forEachIndexed { i, k ->
                    if (i > 0) out.append(',')
                    string(k, out)
                    out.append(':')
                    write(e.getValue(k), out)
                }
                out.append('}')
            }
            is JsonArray -> {
                out.append('[')
                e.forEachIndexed { i, v ->
                    if (i > 0) out.append(',')
                    write(v, out)
                }
                out.append(']')
            }
            is JsonPrimitive -> when {
                e.isString -> string(e.content, out)
                e.content == "true" || e.content == "false" -> out.append(e.content)
                else -> out.append(number(e.content.toDoubleOrNull() ?: throw IllegalArgumentException("not a JSON number: ${e.content}")))
            }
        }
    }

    private fun string(s: String, out: StringBuilder) {
        out.append('"')
        for (c in s) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\t' -> out.append("\\t")
                c == '\n' -> out.append("\\n")
                c == '\u000C' -> out.append("\\f")
                c == '\r' -> out.append("\\r")
                c < ' ' -> out.append("\\u").append(String.format(java.util.Locale.ROOT, "%04x", c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    /** ECMAScript's `Number::toString(x)` (ECMA-262 §6.1.6.1.20): the shortest round-trip digits, nearest x on ties. */
    fun number(x: Double): String {
        require(!x.isNaN() && !x.isInfinite()) { "JCS has no NaN or Infinity" }
        if (x == 0.0) return "0" // also -0
        val (digits, n) = shortest(Math.abs(x))
        val k = digits.length
        val body = when {
            n in k..21 -> digits + "0".repeat(n - k)
            n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
            n in -5..0 -> "0." + "0".repeat(-n) + digits
            else -> {
                val e = n - 1
                digits[0] + (if (k > 1) "." + digits.substring(1) else "") + "e" + (if (e >= 0) "+" else "-") + Math.abs(e)
            }
        }
        return (if (x < 0) "-" else "") + body
    }

    /**
     * The fewest significant digits s (no trailing zeros) and exponent n with 0.s × 10^n reading back as [x].
     * Not `Double.toString`: its digits aren't the shortest on every JDK and Android release. For each
     * precision the exact value is rounded both ways; the nearest candidate that round-trips wins.
     */
    private fun shortest(x: Double): Pair<String, Int> {
        val exact = BigDecimal(x)
        for (p in 1..17) {
            val near = exact.round(MathContext(p, RoundingMode.HALF_EVEN))
            val best = listOf(near, near.add(near.ulp()), near.subtract(near.ulp()))
                .filter { it.signum() > 0 && it.precision() <= p && it.toString().toDouble() == x }
                .minByOrNull { it.subtract(exact).abs() }
                ?: continue
            val stripped = best.stripTrailingZeros()
            val digits = stripped.unscaledValue().toString()
            return digits to (digits.length - stripped.scale())
        }
        error("no round-trip form for $x") // 17 digits always round-trip
    }
}
