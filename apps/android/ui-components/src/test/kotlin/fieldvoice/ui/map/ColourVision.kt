package fieldvoice.ui.map

import android.graphics.Bitmap
import kotlin.math.pow

/**
 * Colour vision deficiencies, simulated (T8.4): Machado, Oliveira and Fernandes 2009 at full severity, applied in
 * linear RGB; [ACHROMATOPSIA] keeps luminance only (no colour at all, and a stand-in for a washed-out screen in sun).
 */
internal enum class ColourVision(private val m: FloatArray?) {
    NORMAL(null),
    PROTANOPIA(floatArrayOf(0.152286f, 1.052583f, -0.204868f, 0.114503f, 0.786281f, 0.099216f, -0.003882f, -0.048116f, 1.051998f)),
    DEUTERANOPIA(floatArrayOf(0.367322f, 0.860646f, -0.227968f, 0.280085f, 0.672501f, 0.047413f, -0.011820f, 0.042940f, 0.968881f)),
    TRITANOPIA(floatArrayOf(1.255528f, -0.076749f, -0.178779f, -0.078411f, 0.930809f, 0.147602f, 0.004733f, 0.691367f, 0.303900f)),
    ACHROMATOPSIA(floatArrayOf(0.2126f, 0.7152f, 0.0722f, 0.2126f, 0.7152f, 0.0722f, 0.2126f, 0.7152f, 0.0722f));

    /** [argb] as this vision sees it (alpha kept). */
    fun simulate(argb: Int): Int {
        val m = m ?: return argb
        val r = lin((argb shr 16) and 0xff); val g = lin((argb shr 8) and 0xff); val b = lin(argb and 0xff)
        fun ch(i: Int) = enc(m[i * 3] * r + m[i * 3 + 1] * g + m[i * 3 + 2] * b)
        return (argb and 0xff000000.toInt()) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
    }

    fun simulate(bmp: Bitmap): Bitmap {
        val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(out.width * out.height)
        out.getPixels(px, 0, out.width, 0, 0, out.width, out.height)
        for (i in px.indices) px[i] = simulate(px[i])
        out.setPixels(px, 0, out.width, 0, 0, out.width, out.height)
        return out
    }

    companion object {
        private fun lin(c: Int): Float = (c / 255f).let { if (it <= 0.04045f) it / 12.92f else ((it + 0.055f) / 1.055f).pow(2.4f) }
        private fun enc(l: Float): Int {
            val v = l.coerceIn(0f, 1f)
            val s = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1 / 2.4f) - 0.055f
            return (s * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        /** WCAG relative luminance of an opaque colour. */
        fun luminance(argb: Int): Float =
            0.2126f * lin((argb shr 16) and 0xff) + 0.7152f * lin((argb shr 8) and 0xff) + 0.0722f * lin(argb and 0xff)

        /** WCAG contrast ratio, 1 to 21. */
        fun contrast(a: Int, b: Int): Float {
            val la = luminance(a); val lb = luminance(b)
            return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
        }
    }
}
