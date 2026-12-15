package fieldvoice.core.audio.android

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import fieldvoice.core.audio.flac.FlacEncoderBackend
import fieldvoice.core.audio.flac.FlacStream
import fieldvoice.core.audio.flac.FlacStreamInfo
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * FLAC through the platform `audio/flac` MediaCodec encoder (08 §4.5, F14). The platform has no FLAC
 * muxer, so we take the codec's raw output, drop whatever header it emits (codec-config `fLaC` +
 * metadata, whose STREAMINFO has no total or MD5 because the codec can't seek back), and write our
 * own `fLaC` + STREAMINFO: block sizes from the codec's STREAMINFO, our total sample count and MD5,
 * frame sizes 0 (= unknown, allowed by RFC 9639).
 *
 * A fresh codec per chunk, so frame numbers start at 0. Every chunk is verified by decoding before
 * use (`ChunkEncoder`), and the device must pass `FlacSelfTest` before this backend is chosen.
 */
class MediaCodecFlacEncoder(
    private val compressionLevel: Int = 5,
    private val timeoutMs: Long = 60_000,
) : FlacEncoderBackend {
    override val id: String = "mediacodec"

    override fun encode(pcm: ShortArray, off: Int, len: Int, sampleRate: Int): ByteArray {
        require(off >= 0 && len >= 0 && off + len <= pcm.size)
        val raw = runCodec(pcm, off, len, sampleRate)
        val (codecInfo, framesStart) = splitHeader(raw)
        val info = FlacStreamInfo(
            minBlockSize = codecInfo?.minBlockSize ?: 0,
            maxBlockSize = codecInfo?.maxBlockSize ?: 0,
            minFrameSize = 0,
            maxFrameSize = 0,
            sampleRate = sampleRate,
            channels = 1,
            bitsPerSample = 16,
            totalSamples = len.toLong(),
            md5 = FlacStream.md5Pcm16(pcm, off, len),
        )
        val header = FlacStream.header(info)
        val out = ByteArray(header.size + raw.size - framesStart)
        header.copyInto(out)
        raw.copyInto(out, header.size, framesStart, raw.size)
        return out
    }

    private fun runCodec(pcm: ShortArray, off: Int, len: Int, sampleRate: Int): ByteArray {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, compressionLevel)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, INPUT_FRAMES * 2)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
        val out = ByteArrayOutputStream(len + 4_096)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            var fed = 0
            var inputDone = false
            var outputDone = false
            var chunk = ByteArray(0)
            while (!outputDone) {
                if (System.nanoTime() > deadline) throw IOException("MediaCodec FLAC encoder timed out")
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(DEQUEUE_US)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        buf.clear()
                        val n = minOf(len - fed, buf.remaining() / 2, INPUT_FRAMES)
                        for (j in 0 until n) {
                            val v = pcm[off + fed + j].toInt()
                            buf.put(v.toByte())
                            buf.put((v shr 8).toByte())
                        }
                        val ptsUs = fed * 1_000_000L / sampleRate
                        fed += n
                        inputDone = fed >= len
                        codec.queueInputBuffer(idx, 0, n * 2, ptsUs, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                val o = codec.dequeueOutputBuffer(info, DEQUEUE_US)
                if (o >= 0) {
                    if (info.size > 0) {
                        val buf = codec.getOutputBuffer(o)!!
                        buf.position(info.offset)
                        if (chunk.size < info.size) chunk = ByteArray(info.size)
                        buf.get(chunk, 0, info.size)
                        out.write(chunk, 0, info.size)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        } finally {
            try { codec.stop() } catch (_: IllegalStateException) {}
            codec.release()
        }
        return out.toByteArray()
    }

    companion object {
        private const val INPUT_FRAMES = 4_096
        private const val DEQUEUE_US = 10_000L

        /**
         * If [raw] starts with `fLaC`, skips its metadata blocks; returns the codec's STREAMINFO (if
         * any) and the offset of the first frame.
         */
        internal fun splitHeader(raw: ByteArray): Pair<FlacStreamInfo?, Int> {
            if (raw.size < 4 || !raw.copyOfRange(0, 4).contentEquals(FlacStream.MAGIC)) return null to 0
            var pos = 4
            var info: FlacStreamInfo? = null
            while (pos + 4 <= raw.size) {
                val last = raw[pos].toInt() and 0x80 != 0
                val type = raw[pos].toInt() and 0x7F
                val len = ((raw[pos + 1].toInt() and 0xFF) shl 16) or ((raw[pos + 2].toInt() and 0xFF) shl 8) or (raw[pos + 3].toInt() and 0xFF)
                if (type == 0 && len == FlacStreamInfo.LENGTH && pos + 4 + len <= raw.size) info = FlacStreamInfo.parse(raw, pos + 4)
                pos += 4 + len
                if (last) break
                // Some encoders emit STREAMINFO without the last flag and frames right after it.
                if (pos + 1 < raw.size && raw[pos].toInt() and 0xFF == 0xFF && raw[pos + 1].toInt() and 0xFE == 0xF8) break
            }
            return info to minOf(pos, raw.size)
        }
    }
}
