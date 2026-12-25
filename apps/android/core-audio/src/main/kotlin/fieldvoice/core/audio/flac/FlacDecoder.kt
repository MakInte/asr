package fieldvoice.core.audio.flac

import java.security.MessageDigest

/** Result of [FlacDecoder.decode]: STREAMINFO, every sample per channel, and the frame layout. */
class DecodedFlac(
    val info: FlacStreamInfo,
    /** channels[c][i]: sample i of channel c. */
    val channels: List<IntArray>,
    val frames: List<FrameInfo>,
    /** MD5 of the decoded samples, computed the way STREAMINFO defines it. */
    val md5: ByteArray,
) {
    val totalSamples: Int get() = channels.firstOrNull()?.size ?: 0

    /** Mono 16-bit view (throws for other formats). */
    fun pcm16(): ShortArray {
        require(info.channels == 1 && info.bitsPerSample == 16) { "not mono 16-bit" }
        val c = channels[0]
        return ShortArray(c.size) { c[it].toShort() }
    }

    val md5Matches: Boolean get() = md5.contentEquals(info.md5)
}

data class FrameInfo(val offset: Int, val bytes: Int, val firstSample: Long, val blockSize: Int)

/**
 * A complete FLAC decoder (RFC 9639) for the stream layouts this app meets: any metadata blocks
 * (only STREAMINFO is read), fixed or variable block size, CONSTANT / VERBATIM / FIXED / LPC
 * subframes, wasted bits, Rice and Rice2 residuals with escapes, independent and stereo-decorrelated
 * channels, up to 32 bits per sample. It checks both CRCs and the frame sequence; [DecodedFlac.md5Matches]
 * tells whether the samples match STREAMINFO's MD5.
 *
 * Used by the encoder self-test and by the chunk writer's verify-before-delete step (08 §4.5), so a
 * bad encoder can never cost the PCM it was given.
 */
object FlacDecoder {
    fun decode(b: ByteArray): DecodedFlac {
        if (b.size < FlacStream.HEADER_BYTES || !b.copyOfRange(0, 4).contentEquals(FlacStream.MAGIC)) {
            throw FlacFormatException("missing fLaC marker")
        }
        var pos = 4
        var info: FlacStreamInfo? = null
        while (true) {
            if (pos + 4 > b.size) throw FlacFormatException("truncated metadata")
            val last = b[pos].toInt() and 0x80 != 0
            val type = b[pos].toInt() and 0x7F
            val len = ((b[pos + 1].toInt() and 0xFF) shl 16) or ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + len > b.size) throw FlacFormatException("truncated metadata block")
            if (type == 0) {
                if (info != null || len != FlacStreamInfo.LENGTH) throw FlacFormatException("bad STREAMINFO")
                info = FlacStreamInfo.parse(b, pos)
            } else if (info == null) {
                throw FlacFormatException("STREAMINFO must come first")
            }
            pos += len
            if (last) break
        }
        info!!
        val total = info.totalSamples
        val cap = if (total > 0) total.toInt() else 1 shl 16
        val out = Array(info.channels) { IntArray(cap) }
        var outLen = 0
        val frames = ArrayList<FrameInfo>()
        var expectFrameNo = 0L
        var fixedStrategy: Boolean? = null
        val md = MessageDigest.getInstance("MD5")

        while (pos < b.size) {
            val r = BitReader(b, pos)
            val frame = readFrame(r, info, b, pos)
            if (fixedStrategy == null) fixedStrategy = frame.fixed
            if (fixedStrategy != frame.fixed) throw FlacFormatException("blocking strategy changed")
            if (frame.fixed && frame.number != expectFrameNo) throw FlacFormatException("frame ${frame.number}, expected $expectFrameNo")
            if (!frame.fixed && frame.number != outLen.toLong()) throw FlacFormatException("sample ${frame.number}, expected $outLen")
            expectFrameNo++
            val n = frame.blockSize
            if (outLen + n > out[0].size) {
                val grow = maxOf(out[0].size * 2, outLen + n)
                for (c in out.indices) out[c] = out[c].copyOf(grow)
            }
            for (c in out.indices) frame.samples[c].copyInto(out[c], outLen, 0, n)
            updateMd5(md, frame.samples, n, info.bitsPerSample)
            frames += FrameInfo(pos, r.bytePos - pos, outLen.toLong(), n)
            outLen += n
            pos = r.bytePos
        }
        if (total > 0 && outLen.toLong() != total) throw FlacFormatException("decoded $outLen samples, STREAMINFO says $total")
        return DecodedFlac(info, out.map { it.copyOf(outLen) }, frames, md.digest())
    }

    private class Frame(val fixed: Boolean, val number: Long, val blockSize: Int, val samples: Array<IntArray>)

    private fun readFrame(r: BitReader, info: FlacStreamInfo, b: ByteArray, start: Int): Frame {
        val sync = r.readInt(15)
        if (sync != 0x7FFC) throw FlacFormatException("lost frame sync at byte $start")
        val fixed = r.readInt(1) == 0
        val bsCode = r.readInt(4)
        val srCode = r.readInt(4)
        val chCode = r.readInt(4)
        val ssCode = r.readInt(3)
        if (r.readInt(1) != 0) throw FlacFormatException("reserved bit set")
        val number = r.readUtf8()
        val blockSize = when (bsCode) {
            0 -> throw FlacFormatException("reserved block size")
            1 -> 192
            in 2..5 -> 576 shl (bsCode - 2)
            6 -> r.readInt(8) + 1
            7 -> r.readInt(16) + 1
            else -> 256 shl (bsCode - 8)
        }
        when (srCode) {
            12 -> r.read(8)
            13, 14 -> r.read(16)
            15 -> throw FlacFormatException("invalid sample rate code")
        }
        val bps = when (ssCode) {
            0 -> info.bitsPerSample
            1 -> 8; 2 -> 12; 4 -> 16; 5 -> 20; 6 -> 24; 7 -> 32
            else -> throw FlacFormatException("reserved sample size")
        }
        val crc8Pos = r.bytePos
        if (r.readInt(8) != FlacCrc.crc8(b, start, crc8Pos)) throw FlacFormatException("frame header CRC-8 mismatch at byte $start")

        val channels = when {
            chCode <= 7 -> chCode + 1
            chCode <= 10 -> 2
            else -> throw FlacFormatException("reserved channel assignment")
        }
        if (channels != info.channels) throw FlacFormatException("channel count differs from STREAMINFO")
        val samples = Array(channels) { c ->
            val extra = when {
                chCode == 8 && c == 1 -> 1 // left/side: side
                chCode == 9 && c == 0 -> 1 // side/right: side
                chCode == 10 && c == 1 -> 1 // mid/side: side
                else -> 0
            }
            readSubframe(r, blockSize, bps + extra)
        }
        when (chCode) {
            8 -> for (i in 0 until blockSize) samples[1][i] = samples[0][i] - samples[1][i]
            9 -> for (i in 0 until blockSize) samples[0][i] = samples[0][i] + samples[1][i]
            10 -> for (i in 0 until blockSize) {
                val side = samples[1][i]
                val mid = (samples[0][i].toLong() shl 1) or (side.toLong() and 1)
                samples[0][i] = ((mid + side) shr 1).toInt()
                samples[1][i] = ((mid - side) shr 1).toInt()
            }
        }
        r.alignToByte()
        val crc16Pos = r.bytePos
        if (r.readInt(16) != FlacCrc.crc16(b, start, crc16Pos)) throw FlacFormatException("frame CRC-16 mismatch at byte $start")
        return Frame(fixed, number, blockSize, samples)
    }

    private fun readSubframe(r: BitReader, n: Int, bpsIn: Int): IntArray {
        if (r.readInt(1) != 0) throw FlacFormatException("subframe padding bit set")
        val type = r.readInt(6)
        var wasted = 0
        if (r.readInt(1) == 1) wasted = r.readUnary() + 1
        val bps = bpsIn - wasted
        if (bps <= 0) throw FlacFormatException("too many wasted bits")
        val x = IntArray(n)
        val predOrder = when (type) { in 8..12 -> type - 8; in 32..63 -> type - 31; else -> 0 }
        if (predOrder > n) throw FlacFormatException("predictor order $predOrder > block size $n")
        when {
            type == 0 -> x.fill(r.readSigned(bps))
            type == 1 -> for (i in 0 until n) x[i] = r.readSigned(bps)
            type in 8..12 -> {
                val order = type - 8
                for (i in 0 until order) x[i] = r.readSigned(bps)
                readResidual(r, n, order, x)
                when (order) {
                    1 -> for (i in 1 until n) x[i] += x[i - 1]
                    2 -> for (i in 2 until n) x[i] += 2 * x[i - 1] - x[i - 2]
                    3 -> for (i in 3 until n) x[i] += 3 * x[i - 1] - 3 * x[i - 2] + x[i - 3]
                    4 -> for (i in 4 until n) x[i] += 4 * x[i - 1] - 6 * x[i - 2] + 4 * x[i - 3] - x[i - 4]
                }
            }
            type >= 32 -> {
                val order = type - 31
                for (i in 0 until order) x[i] = r.readSigned(bps)
                val precision = r.readInt(4) + 1
                if (precision == 16) throw FlacFormatException("invalid LPC precision")
                val shift = r.readSigned(5)
                if (shift < 0) throw FlacFormatException("negative LPC shift")
                val coefs = IntArray(order) { r.readSigned(precision) }
                readResidual(r, n, order, x)
                for (i in order until n) {
                    var sum = 0L
                    for (j in 0 until order) sum += coefs[j].toLong() * x[i - 1 - j]
                    x[i] += (sum shr shift).toInt()
                }
            }
            else -> throw FlacFormatException("reserved subframe type $type")
        }
        if (wasted > 0) for (i in 0 until n) x[i] = x[i] shl wasted
        return x
    }

    /** Reads residuals into x[order until n] (the predictor adds to them in place). */
    private fun readResidual(r: BitReader, n: Int, order: Int, x: IntArray) {
        val method = r.readInt(2)
        if (method > 1) throw FlacFormatException("reserved residual coding method")
        val paramBits = if (method == 0) 4 else 5
        val escape = (1 shl paramBits) - 1
        val po = r.readInt(4)
        val parts = 1 shl po
        if (n % parts != 0 || (n shr po) < order) throw FlacFormatException("bad partition order")
        var i = order
        for (p in 0 until parts) {
            val count = (n shr po) - if (p == 0) order else 0
            val k = r.readInt(paramBits)
            if (k == escape) {
                val bits = r.readInt(5)
                repeat(count) { x[i++] = r.readSigned(bits) }
            } else {
                repeat(count) { x[i++] = r.readRice(k) }
            }
        }
    }

    private fun updateMd5(md: MessageDigest, s: Array<IntArray>, n: Int, bps: Int) {
        val bytesPer = (bps + 7) / 8
        val tmp = ByteArray(n * s.size * bytesPer)
        var k = 0
        for (i in 0 until n) for (c in s.indices) {
            var v = s[c][i]
            repeat(bytesPer) { tmp[k++] = v.toByte(); v = v shr 8 }
        }
        md.update(tmp)
    }
}
