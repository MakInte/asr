package fieldvoice.core.audio.flac

import java.security.MessageDigest

/** The STREAMINFO metadata block (RFC 9639 §8.2). Sizes of 0 mean "unknown". */
data class FlacStreamInfo(
    val minBlockSize: Int,
    val maxBlockSize: Int,
    val minFrameSize: Int,
    val maxFrameSize: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val totalSamples: Long,
    /** MD5 of the decoded samples (little-endian, interleaved, [bitsPerSample] rounded up to bytes). */
    val md5: ByteArray,
) {
    init {
        require(minBlockSize in 0..0xFFFF && maxBlockSize in 0..0xFFFF)
        require(minFrameSize in 0..0xFFFFFF && maxFrameSize in 0..0xFFFFFF)
        require(sampleRate in 1..0xFFFFF && channels in 1..8 && bitsPerSample in 4..32)
        require(totalSamples in 0 until (1L shl 36) && md5.size == 16)
    }

    /** The 34-byte body. */
    fun toBytes(): ByteArray {
        val w = BitWriter(64)
        w.write(minBlockSize, 16)
        w.write(maxBlockSize, 16)
        w.write(minFrameSize, 24)
        w.write(maxFrameSize, 24)
        w.write(sampleRate, 20)
        w.write(channels - 1, 3)
        w.write(bitsPerSample - 1, 5)
        w.write(totalSamples ushr 32, 4)
        w.write(totalSamples and 0xFFFFFFFFL, 32)
        md5.forEach { w.write(it.toInt() and 0xFF, 8) }
        return w.toByteArray().also { check(it.size == LENGTH) }
    }

    override fun equals(other: Any?) = other is FlacStreamInfo && toBytes().contentEquals(other.toBytes())
    override fun hashCode() = toBytes().contentHashCode()
    override fun toString() =
        "FlacStreamInfo(block=$minBlockSize..$maxBlockSize, frame=$minFrameSize..$maxFrameSize, " +
            "rate=$sampleRate, ch=$channels, bps=$bitsPerSample, total=$totalSamples, md5=${md5.toHex()})"

    companion object {
        const val LENGTH = 34

        fun parse(b: ByteArray, off: Int): FlacStreamInfo {
            val r = BitReader(b, off, off + LENGTH)
            return FlacStreamInfo(
                minBlockSize = r.readInt(16),
                maxBlockSize = r.readInt(16),
                minFrameSize = r.readInt(24),
                maxFrameSize = r.readInt(24),
                sampleRate = r.readInt(20),
                channels = r.readInt(3) + 1,
                bitsPerSample = r.readInt(5) + 1,
                totalSamples = (r.read(4) shl 32) or r.read(32),
                md5 = b.copyOfRange(off + 18, off + 34),
            )
        }
    }
}

/** Native FLAC stream layout: `fLaC`, then STREAMINFO as the only (last) metadata block, then frames. */
object FlacStream {
    val MAGIC = byteArrayOf(0x66, 0x4C, 0x61, 0x43) // "fLaC"

    /** Bytes before the first frame of an [assemble]d stream. */
    const val HEADER_BYTES = 4 + 4 + FlacStreamInfo.LENGTH

    fun header(info: FlacStreamInfo): ByteArray {
        val out = ByteArray(HEADER_BYTES)
        MAGIC.copyInto(out, 0)
        out[4] = 0x80.toByte() // last-metadata-block flag, type 0 = STREAMINFO
        out[5] = 0
        out[6] = 0
        out[7] = FlacStreamInfo.LENGTH.toByte()
        info.toBytes().copyInto(out, 8)
        return out
    }

    /** MD5 over mono 16-bit samples as FLAC defines it (signed little-endian). */
    fun md5Pcm16(pcm: ShortArray, off: Int = 0, len: Int = pcm.size - off): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        val tmp = ByteArray(8192)
        var i = off
        val end = off + len
        while (i < end) {
            val n = minOf(tmp.size / 2, end - i)
            for (j in 0 until n) {
                val s = pcm[i + j].toInt()
                tmp[2 * j] = s.toByte()
                tmp[2 * j + 1] = (s shr 8).toByte()
            }
            md.update(tmp, 0, 2 * n)
            i += n
        }
        return md.digest()
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
