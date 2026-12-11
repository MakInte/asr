package fieldvoice.core.audio.flac

/** Thrown for any stream that isn't valid FLAC (bad sync, CRC, MD5, reserved codes). */
class FlacFormatException(message: String) : RuntimeException(message)

/** FLAC's CRC-8 (poly 0x07) and CRC-16 (poly 0x8005), both MSB-first with initial value 0. */
internal object FlacCrc {
    private val CRC8 = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x07 else c shl 1 }
        c and 0xFF
    }
    private val CRC16 = IntArray(256) { i ->
        var c = i shl 8
        repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x8005 else c shl 1 }
        c and 0xFFFF
    }

    fun crc8(b: ByteArray, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to) c = CRC8[c xor (b[i].toInt() and 0xFF)]
        return c
    }

    fun crc16(b: ByteArray, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to) c = ((c shl 8) and 0xFFFF) xor CRC16[(c ushr 8) xor (b[i].toInt() and 0xFF)]
        return c
    }
}

/** MSB-first bit writer into a growable byte array. */
internal class BitWriter(initialBytes: Int = 1 shl 16) {
    private var buf = ByteArray(initialBytes)
    private var bytePos = 0
    private var acc = 0L // pending bits, right-aligned
    private var accBits = 0

    /** Bytes completed so far (call [alignToByte] first for an exact count). */
    val byteLength: Int get() = bytePos

    val isByteAligned: Boolean get() = accBits == 0

    /** Writes the low [n] (0..32) bits of [value]. */
    fun write(value: Long, n: Int) {
        if (n == 0) return
        require(n in 1..32)
        acc = (acc shl n) or (value and ((1L shl n) - 1))
        accBits += n
        while (accBits >= 8) {
            accBits -= 8
            putByte((acc ushr accBits).toInt())
        }
        acc = acc and ((1L shl accBits) - 1)
    }

    fun write(value: Int, n: Int) = write(value.toLong(), n)

    /** [q] zero bits then a one. */
    fun writeUnary(q: Int) {
        var left = q
        while (left >= 32) { write(0L, 32); left -= 32 }
        write(1L, left + 1)
    }

    /** One Rice-coded signed value with parameter [k] (zig-zag folded). */
    fun writeRice(v: Int, k: Int) {
        val u = (v shl 1) xor (v shr 31)
        writeUnary(u ushr k)
        if (k > 0) write((u and ((1 shl k) - 1)).toLong(), k)
    }

    /** FLAC's "UTF-8" coding of a frame or sample number (up to 36 bits). */
    fun writeUtf8(v: Long) {
        require(v >= 0 && v < (1L shl 36))
        if (v < 0x80) { write(v, 8); return }
        var n = 2
        while (v >= (1L shl (5 * n + 1))) n++ // n continuation-bearing bytes in total
        val first = ((0xFF00 ushr n) and 0xFF).toLong() or (v ushr (6 * (n - 1)))
        write(first and 0xFF, 8)
        for (i in n - 2 downTo 0) write(0x80L or ((v ushr (6 * i)) and 0x3F), 8)
    }

    fun alignToByte() {
        if (accBits > 0) write(0L, 8 - accBits)
    }

    fun bytes(): ByteArray = buf

    fun toByteArray(): ByteArray {
        check(accBits == 0) { "not byte aligned" }
        return buf.copyOf(bytePos)
    }

    private fun putByte(b: Int) {
        if (bytePos == buf.size) buf = buf.copyOf(buf.size * 2)
        buf[bytePos++] = b.toByte()
    }
}

/** MSB-first bit reader over a byte array. */
internal class BitReader(private val b: ByteArray, startByte: Int = 0, private val endByte: Int = b.size) {
    private var bitPos: Long = startByte * 8L

    val bytePos: Int get() = (bitPos ushr 3).toInt()
    val isByteAligned: Boolean get() = bitPos and 7L == 0L
    val hasMore: Boolean get() = bitPos < endByte * 8L

    /** Unsigned read of [n] (0..32) bits. */
    fun read(n: Int): Long {
        require(n in 0..32)
        if (bitPos + n > endByte * 8L) throw FlacFormatException("unexpected end of stream")
        var v = 0L
        var left = n
        while (left > 0) {
            val byte = b[(bitPos ushr 3).toInt()].toInt() and 0xFF
            val off = (bitPos and 7L).toInt()
            val take = minOf(8 - off, left)
            val bits = (byte ushr (8 - off - take)) and ((1 shl take) - 1)
            v = (v shl take) or bits.toLong()
            left -= take
            bitPos += take
        }
        return v
    }

    fun readInt(n: Int): Int = read(n).toInt()

    /** Two's-complement read of [n] (1..32) bits. */
    fun readSigned(n: Int): Int {
        if (n == 0) return 0
        val v = read(n)
        return ((v shl (64 - n)) shr (64 - n)).toInt()
    }

    fun readUnary(): Int {
        var q = 0
        while (read(1) == 0L) q++
        return q
    }

    fun readRice(k: Int): Int {
        val q = readUnary().toLong()
        val u = (q shl k) or read(k)
        return ((u ushr 1) xor -(u and 1)).toInt()
    }

    fun readUtf8(): Long {
        val first = readInt(8)
        if (first and 0x80 == 0) return first.toLong()
        var n = 0
        while (n < 8 && (first shl n) and 0x80 != 0) n++
        if (n == 1 || n > 7) throw FlacFormatException("bad UTF-8 number")
        var v = (first and (0x7F ushr n)).toLong()
        repeat(n - 1) {
            val c = readInt(8)
            if (c and 0xC0 != 0x80) throw FlacFormatException("bad UTF-8 continuation")
            v = (v shl 6) or (c and 0x3F).toLong()
        }
        return v
    }

    fun alignToByte() {
        bitPos = (bitPos + 7) and 7L.inv()
    }

    fun skipBytes(n: Int) {
        check(isByteAligned)
        bitPos += n * 8L
    }
}
