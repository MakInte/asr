package fieldvoice.core.audio.flac

/**
 * Pure-Kotlin FLAC encoder for mono 16-bit PCM: fixed-blocksize frames, each channel coded as the
 * cheapest of CONSTANT, VERBATIM or FIXED (orders 0–4) with partitioned Rice residuals. No LPC, so it
 * compresses a little worse than libFLAC level 5, but it is small, deterministic and testable on the
 * host. It is the fallback when a device's MediaCodec encoder fails the self-test (08 §4.5).
 */
class JvmFlacEncoder(
    private val blockSize: Int = DEFAULT_BLOCK_SIZE,
    private val maxPartitionOrder: Int = 6,
) : FlacEncoderBackend {
    init {
        require(blockSize in 16..65535) { "blockSize out of range" }
        require(maxPartitionOrder in 0..8)
    }

    override val id: String = "jvm-fixed"

    override fun encode(pcm: ShortArray, off: Int, len: Int, sampleRate: Int): ByteArray {
        require(off >= 0 && len >= 0 && off + len <= pcm.size)
        val w = BitWriter(maxOf(1 shl 12, len + len / 4 + 64))
        val block = IntArray(blockSize)
        val residual = IntArray(blockSize)
        var minFrame = Int.MAX_VALUE
        var maxFrame = 0
        var frameNo = 0L
        var i = 0
        while (i < len) {
            val n = minOf(blockSize, len - i)
            for (j in 0 until n) block[j] = pcm[off + i + j].toInt()
            val start = w.byteLength
            writeFrame(w, frameNo++, block, n, sampleRate, residual)
            val size = w.byteLength - start
            minFrame = minOf(minFrame, size)
            maxFrame = maxOf(maxFrame, size)
            i += n
        }
        val info = FlacStreamInfo(
            minBlockSize = blockSize,
            maxBlockSize = blockSize,
            minFrameSize = if (len == 0) 0 else minFrame,
            maxFrameSize = maxFrame,
            sampleRate = sampleRate,
            channels = 1,
            bitsPerSample = BPS,
            totalSamples = len.toLong(),
            md5 = FlacStream.md5Pcm16(pcm, off, len),
        )
        val header = FlacStream.header(info)
        val out = ByteArray(header.size + w.byteLength)
        header.copyInto(out)
        w.bytes().copyInto(out, header.size, 0, w.byteLength)
        return out
    }

    private fun writeFrame(w: BitWriter, frameNo: Long, x: IntArray, n: Int, sampleRate: Int, res: IntArray) {
        check(w.isByteAligned)
        val start = w.byteLength
        w.write(0xFFF8, 16) // sync + reserved 0 + fixed-blocksize strategy
        val (bsCode, bsExtraBits) = blockSizeCode(n)
        val srCode = sampleRateCode(sampleRate)
        w.write(bsCode, 4)
        w.write(srCode.first, 4)
        w.write(0, 4) // mono
        w.write(0b100, 3) // 16 bits per sample
        w.write(0, 1)
        w.writeUtf8(frameNo)
        if (bsExtraBits > 0) w.write(n - 1, bsExtraBits)
        if (srCode.second > 0) w.write(srCode.third, srCode.second)
        w.write(FlacCrc.crc8(w.bytes(), start, w.byteLength), 8)
        writeSubframe(w, x, n, res)
        w.alignToByte()
        w.write(FlacCrc.crc16(w.bytes(), start, w.byteLength), 16)
    }

    private fun writeSubframe(w: BitWriter, x: IntArray, n: Int, res: IntArray) {
        if ((1 until n).all { x[it] == x[0] }) {
            w.write(0b0_000000_0, 8)
            w.write(x[0], BPS)
            return
        }
        // Pick the cheapest fixed order; verbatim is the ceiling.
        var bestBits = 8L + n.toLong() * BPS
        var bestOrder = -1
        var bestPlan: RicePlan? = null
        for (order in 0..minOf(MAX_FIXED_ORDER, n - 1)) {
            fixedResidual(x, n, order, res)
            val plan = planRice(res, n, order)
            val bits = 8L + order.toLong() * BPS + plan.bits
            if (bits < bestBits) {
                bestBits = bits
                bestOrder = order
                bestPlan = plan
            }
        }
        if (bestOrder < 0) {
            w.write(0b0_000001_0, 8)
            for (j in 0 until n) w.write(x[j], BPS)
            return
        }
        w.write(0b0_001000_0 or (bestOrder shl 1), 8)
        for (j in 0 until bestOrder) w.write(x[j], BPS)
        fixedResidual(x, n, bestOrder, res)
        writeResidual(w, res, n, bestOrder, bestPlan!!)
    }

    private class RicePlan(val partitionOrder: Int, val params: IntArray, val bits: Long)

    /** Best partition order and Rice parameters for residual samples res[order until n]. */
    private fun planRice(res: IntArray, n: Int, order: Int): RicePlan {
        var best: RicePlan? = null
        for (po in 0..maxPartitionOrder) {
            if (n % (1 shl po) != 0) break
            val part = n shr po
            if (part <= order) break
            val params = IntArray(1 shl po)
            var bits = 2L + 4L // coding method + partition order
            for (p in 0 until (1 shl po)) {
                val from = if (p == 0) order else p * part
                val to = (p + 1) * part
                var sum = 0L
                for (j in from until to) sum += zigzag(res[j])
                val count = to - from
                val guess = if (count == 0 || sum <= count) 0
                else minOf(MAX_RICE_PARAM, 63 - java.lang.Long.numberOfLeadingZeros(sum / count))
                var bestK = 0
                var bestKBits = Long.MAX_VALUE
                for (k in maxOf(0, guess - 1)..minOf(MAX_RICE_PARAM, guess + 1)) {
                    var b = count.toLong() * (k + 1)
                    for (j in from until to) b += (zigzag(res[j]) ushr k)
                    if (b < bestKBits) { bestKBits = b; bestK = k }
                }
                params[p] = bestK
                bits += 4 + bestKBits
            }
            if (best == null || bits < best.bits) best = RicePlan(po, params, bits)
        }
        return best!!
    }

    private fun writeResidual(w: BitWriter, res: IntArray, n: Int, order: Int, plan: RicePlan) {
        w.write(0b00, 2) // Rice, 4-bit parameters
        w.write(plan.partitionOrder, 4)
        val part = n shr plan.partitionOrder
        for (p in plan.params.indices) {
            val k = plan.params[p]
            w.write(k, 4)
            val from = if (p == 0) order else p * part
            for (j in from until (p + 1) * part) w.writeRice(res[j], k)
        }
    }

    companion object {
        /** 4096 frames = 256 ms at 16 kHz (libFLAC's default for levels 3–8). */
        const val DEFAULT_BLOCK_SIZE = 4096
        private const val BPS = 16
        private const val MAX_FIXED_ORDER = 4
        private const val MAX_RICE_PARAM = 14

        private fun zigzag(v: Int): Long = ((v shl 1) xor (v shr 31)).toLong() and 0xFFFFFFFFL

        /** Residual of the fixed predictor of [order] (RFC 9639 §9.2.5); res[0 until order] is unused. */
        internal fun fixedResidual(x: IntArray, n: Int, order: Int, res: IntArray) {
            when (order) {
                0 -> for (i in 0 until n) res[i] = x[i]
                1 -> for (i in 1 until n) res[i] = x[i] - x[i - 1]
                2 -> for (i in 2 until n) res[i] = x[i] - 2 * x[i - 1] + x[i - 2]
                3 -> for (i in 3 until n) res[i] = x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
                4 -> for (i in 4 until n) res[i] = x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
                else -> error("order $order")
            }
        }

        /** (4-bit code, bits of the explicit block size field after the header). */
        internal fun blockSizeCode(n: Int): Pair<Int, Int> = when (n) {
            192 -> 0b0001 to 0
            576, 1152, 2304, 4608 -> (2 + Integer.numberOfTrailingZeros(n / 576)) to 0
            256, 512, 1024, 2048, 4096, 8192, 16384, 32768 -> (8 + Integer.numberOfTrailingZeros(n / 256)) to 0
            else -> if (n <= 256) 0b0110 to 8 else 0b0111 to 16
        }

        /** (4-bit code, explicit field bits, explicit field value). */
        internal fun sampleRateCode(rate: Int): Triple<Int, Int, Int> = when (rate) {
            88_200 -> Triple(0b0001, 0, 0)
            176_400 -> Triple(0b0010, 0, 0)
            192_000 -> Triple(0b0011, 0, 0)
            8_000 -> Triple(0b0100, 0, 0)
            16_000 -> Triple(0b0101, 0, 0)
            22_050 -> Triple(0b0110, 0, 0)
            24_000 -> Triple(0b0111, 0, 0)
            32_000 -> Triple(0b1000, 0, 0)
            44_100 -> Triple(0b1001, 0, 0)
            48_000 -> Triple(0b1010, 0, 0)
            96_000 -> Triple(0b1011, 0, 0)
            else -> when {
                rate % 1000 == 0 && rate / 1000 <= 255 -> Triple(0b1100, 8, rate / 1000)
                rate <= 65535 -> Triple(0b1101, 16, rate)
                rate % 10 == 0 && rate / 10 <= 65535 -> Triple(0b1110, 16, rate / 10)
                else -> Triple(0b0000, 0, 0)
            }
        }
    }
}
