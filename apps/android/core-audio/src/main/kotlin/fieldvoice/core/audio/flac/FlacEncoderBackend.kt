package fieldvoice.core.audio.flac

/**
 * Turns one chunk of mono 16-bit PCM into a complete native FLAC stream (`fLaC` + STREAMINFO with
 * the right total samples and MD5 + frames), 08 §4.5 / F14. Implementations: [JvmFlacEncoder] (pure
 * Kotlin, runs anywhere) and `MediaCodecFlacEncoder` (Android `audio/flac`, headers written by us).
 *
 * One call per chunk; implementations need not be thread-safe across concurrent calls.
 */
interface FlacEncoderBackend {
    /** Stable id for logs and the self-test result, e.g. `jvm-fixed`, `mediacodec`. */
    val id: String

    fun encode(pcm: ShortArray, off: Int = 0, len: Int = pcm.size - off, sampleRate: Int = 16_000): ByteArray
}
