package fieldvoice.core.audio.fixture

import fieldvoice.core.audio.PcmRing
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Generated 16 kHz mono PCM16 test audio. `*.wav` is gitignored repo-wide, so fixtures are built in
 * code rather than committed.
 */
object TestAudio {
    const val RATE = PcmRing.SAMPLE_RATE

    fun frames(ms: Int): Int = (ms.toLong() * RATE / 1000).toInt()

    /** A tone. The default phase keeps the first sample off zero, so it can't extend an adjacent zero run. */
    fun sine(ms: Int, hz: Double = 440.0, amplitude: Int = 8_000, phase: Double = 0.5): ShortArray =
        ShortArray(frames(ms)) { i -> (amplitude * sin(2 * PI * hz * i / RATE + phase)).roundToInt().toShort() }

    /** Exact digital zeros: what a blocked mic delivers. */
    fun zeros(ms: Int): ShortArray = ShortArray(frames(ms))

    /**
     * Very quiet audio that is never exactly zero: ±1..[maxAmplitude] LSB, like a real mic in a
     * silent room. Must not trigger the zero-run detector.
     */
    fun quietNonZero(ms: Int, maxAmplitude: Int = 2, seed: Int = 7): ShortArray {
        val r = Random(seed)
        return ShortArray(frames(ms)) {
            val m = r.nextInt(1, maxAmplitude + 1)
            (if (r.nextBoolean()) m else -m).toShort()
        }
    }

    /** Sample i is i truncated to 16 bits: lets a reader check continuity frame by frame. */
    fun counting(ms: Int, from: Long = 0): ShortArray = ShortArray(frames(ms)) { i -> (from + i).toShort() }

    fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) { p.copyInto(out, o); o += p.size }
        return out
    }
}

/** Minimal RIFF/WAVE PCM16 reader and writer, enough for fixtures. */
object Wav {
    /** Reads a 16 kHz mono PCM16 WAV; anything else is rejected. */
    fun read(input: InputStream): ShortArray {
        val bytes = input.readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a RIFF/WAVE file" }
        var pos = 12
        var fmtOk = false
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = bb.getInt(pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    val format = bb.getShort(body).toInt()
                    val channels = bb.getShort(body + 2).toInt()
                    val rate = bb.getInt(body + 4)
                    val bits = bb.getShort(body + 14).toInt()
                    require(format == 1 && channels == 1 && rate == TestAudio.RATE && bits == 16) {
                        "need 16 kHz mono PCM16, got format=$format ch=$channels rate=$rate bits=$bits"
                    }
                    fmtOk = true
                }
                "data" -> {
                    require(fmtOk) { "data before fmt" }
                    val n = minOf(size, bytes.size - body) / 2
                    return ShortArray(n) { i -> bb.getShort(body + 2 * i) }
                }
            }
            pos = body + size + (size and 1)
        }
        error("no data chunk")
    }

    /** Raw little-endian PCM16 (`.pcm`, `.pcm.part`). */
    fun readPcm16le(input: InputStream): ShortArray {
        val bytes = DataInputStream(input).readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(bytes.size / 2) { i -> bb.getShort(2 * i) }
    }

    fun encode(samples: ShortArray): ByteArray {
        val data = samples.size * 2
        val bb = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(TestAudio.RATE)
            .putInt(TestAudio.RATE * 2).putShort(2).putShort(16)
        bb.put("data".toByteArray()).putInt(data)
        samples.forEach { bb.putShort(it) }
        return ByteArrayOutputStream().also { it.write(bb.array()) }.toByteArray()
    }
}
