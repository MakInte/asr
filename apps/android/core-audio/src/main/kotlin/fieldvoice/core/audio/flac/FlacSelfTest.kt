package fieldvoice.core.audio.flac

/** Outcome of [FlacSelfTest.run] for one backend; [toLogString] is safe to log (no audio, no PII). */
data class FlacSelfTestResult(
    val backendId: String,
    val passed: Boolean,
    /** Null when passed; else what went wrong (exception class + message, or the first mismatch). */
    val failure: String?,
    val frames: Int,
    val encodedBytes: Int,
    val elapsedMs: Long,
) {
    /** FLAC bytes / PCM bytes. */
    val ratio: Double get() = if (frames == 0) 0.0 else encodedBytes.toDouble() / (frames * 2)

    fun toLogString() =
        "flac_self_test backend=$backendId passed=$passed frames=$frames bytes=$encodedBytes " +
            "ratio=${"%.3f".format(ratio)} ms=$elapsedMs" + (failure?.let { " failure=$it" } ?: "")
}

/**
 * Encoder self-test (08 §4.5): encode a known signal, decode it with [FlacDecoder], compare samples
 * bit-exactly and check STREAMINFO (total samples, MD5). Run once per install/app update (onboarding)
 * and log the result; [choose] picks the backend the chunk writer uses.
 */
object FlacSelfTest {
    /**
     * 1 s plus a partial block of deterministic test audio at 16 kHz: a chirp, silence (CONSTANT
     * subframes), full-scale extremes, and pseudo-random noise (VERBATIM), so every code path runs.
     */
    fun signal(frames: Int = 16_000 + 1_234): ShortArray {
        var seed = 0x2545F491
        return ShortArray(frames) { i ->
            val t = i / 16_000.0
            when ((i / 2_000) % 5) {
                0 -> (12_000 * Math.sin(2 * Math.PI * (200 + 1_800 * t) * t)).toInt().toShort()
                1 -> 0
                2 -> if (i % 7 < 3) Short.MAX_VALUE else Short.MIN_VALUE
                3 -> {
                    seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                    seed.toShort()
                }
                else -> ((i % 97) * 300 - 14_000).toShort()
            }
        }
    }

    fun run(backend: FlacEncoderBackend, pcm: ShortArray = signal(), sampleRate: Int = 16_000): FlacSelfTestResult {
        val t0 = System.nanoTime()
        var bytes = 0
        val failure = try {
            val enc = backend.encode(pcm, 0, pcm.size, sampleRate)
            bytes = enc.size
            verify(enc, pcm, 0, pcm.size, sampleRate)
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message}"
        } catch (e: LinkageError) {
            "${e.javaClass.simpleName}: ${e.message}"
        }
        return FlacSelfTestResult(backend.id, failure == null, failure, pcm.size, bytes, (System.nanoTime() - t0) / 1_000_000)
    }

    /**
     * Null if [flac] is a valid native FLAC stream (header from us, mono 16-bit at [sampleRate]) whose
     * samples equal pcm[off, off+len) and whose STREAMINFO total and MD5 are right; else the reason.
     */
    fun verify(flac: ByteArray, pcm: ShortArray, off: Int, len: Int, sampleRate: Int = 16_000): String? {
        val d = try { FlacDecoder.decode(flac) } catch (e: RuntimeException) { return "decode: ${e.javaClass.simpleName}: ${e.message}" }
        val i = d.info
        if (i.channels != 1 || i.bitsPerSample != 16 || i.sampleRate != sampleRate) return "format: $i"
        if (i.totalSamples != len.toLong()) return "total_samples ${i.totalSamples} != $len"
        if (!i.md5.contentEquals(FlacStream.md5Pcm16(pcm, off, len))) return "STREAMINFO MD5 wrong"
        if (!d.md5Matches) return "decoded MD5 differs"
        val c = d.channels[0]
        for (k in 0 until len) if (c[k] != pcm[off + k].toInt()) return "sample $k: ${c[k]} != ${pcm[off + k]}"
        return null
    }

    /**
     * Runs the candidates in order and returns the first that passes, falling back to [fallback]
     * (which must pass too, else this throws: the app can't record evidence it can't encode).
     * All results come back for logging.
     */
    fun choose(
        candidates: List<FlacEncoderBackend>,
        fallback: FlacEncoderBackend = JvmFlacEncoder(),
    ): Pair<FlacEncoderBackend, List<FlacSelfTestResult>> {
        val results = ArrayList<FlacSelfTestResult>()
        for (b in candidates + fallback) {
            val r = run(b)
            results += r
            if (r.passed) return b to results
        }
        error("no FLAC encoder passed the self-test: ${results.joinToString { it.toLogString() }}")
    }
}
