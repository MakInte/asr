package fieldvoice.wakeword.sherpa

import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/** WAV and synthetic-audio helpers for the host tests. */
object HostAudio {
    /** 16-bit PCM mono 16 kHz WAV (as `say --data-format=LEI16@16000` writes it). */
    fun readWav(f: File): ShortArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157) { "${f.name}: not RIFF/WAVE" }
        b.position(12)
        while (b.remaining() >= 8) {
            val id = b.int; val len = b.int
            if (id == 0x20746d66) { // "fmt "
                val p = b.position()
                require(b.getShort(p).toInt() == 1 && b.getShort(p + 2).toInt() == 1 && b.getInt(p + 4) == KWS_SAMPLE_RATE && b.getShort(p + 14).toInt() == 16) {
                    "${f.name}: need PCM16 mono 16 kHz"
                }
            }
            if (id == 0x61746164) return ShortArray(len / 2).also { b.asShortBuffer().get(it) } // "data"
            b.position(b.position() + len + (len and 1))
        }
        error("${f.name}: no data chunk")
    }

    /** First and one-past-last sample above ±300 (the clips are clean TTS). */
    fun speechBounds(c: ShortArray): Pair<Int, Int> {
        val first = c.indexOfFirst { abs(it.toInt()) > 300 }.coerceAtLeast(0)
        val last = c.indexOfLast { abs(it.toInt()) > 300 }.let { if (it < 0) c.size else it + 1 }
        return first to last
    }

    fun whiteNoise(seconds: Double, sigma: Double, rnd: java.util.Random): ShortArray =
        ShortArray((seconds * KWS_SAMPLE_RATE).toInt()) { (rnd.nextGaussian() * sigma).roundToInt().coerceIn(-32_768, 32_767).toShort() }
}
