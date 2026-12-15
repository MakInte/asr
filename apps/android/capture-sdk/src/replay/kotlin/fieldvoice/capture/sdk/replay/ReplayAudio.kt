package fieldvoice.capture.sdk.replay

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Where composed cases take their speech: `pos/<keywordId>__<voice>.wav` and `neg/<NN>__<voice>.wav`. */
class ClipSource(val dir: File) {
    fun keyword(id: String, voice: String) = Wav.read(File(dir, "pos/${id}__$voice.wav"))
    fun talk(line: Int, voice: String) = Wav.read(File(dir, "neg/%02d__%s.wav".format(line, voice)))

    /** The read-back voice saying [text] (T4.4), or null if it wasn't rendered. */
    fun tts(text: String, voice: String): ShortArray? = File(dir, "tts/${ttsKey(text)}__$voice.wav").takeIf { it.isFile }?.let(Wav::read)

    /** Where each word of [text] starts in its clip: (char offset, frame), measured by `make-kws-fixtures.sh`. */
    fun ttsWords(text: String, voice: String): List<Pair<Int, Int>>? =
        File(dir, "tts/${ttsKey(text)}__$voice.words").takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }
            ?.map { l -> l.trim().split(' ').let { it[0].toInt() to it[1].toInt() } }

    companion object {
        /** A line's clip name: the first 10 hex digits of its SHA-1 (as `make-kws-fixtures.sh` names them). */
        fun ttsKey(text: String): String =
            java.security.MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(10)
    }

    /** Clip files [script] needs for [voice] that aren't there. */
    fun missing(script: ReplayScript, voice: String): List<File> = (script.audio.mapNotNull {
        when (it) {
            is Segment.Say -> File(dir, "pos/${it.keywordId}__$voice.wav")
            is Segment.Talk -> File(dir, "neg/%02d__%s.wav".format(it.line, voice))
            else -> null
        }
    } + script.tts?.let { t -> script.ttsLines.flatMap { l -> listOf("wav", "words").map { File(dir, "tts/${ttsKey(l)}__${t.voice}.$it") } } }.orEmpty()).filterNot { it.isFile }
}

/** A label's frames in the case audio (see [Point]). */
data class LabelSpan(val start: Int, val onset: Int, val offset: Int, val end: Int)

/** The case audio and where its labels fall. */
class ComposedAudio(val pcm: ShortArray, val labels: Map<String, LabelSpan>) {
    fun frame(t: TimeRef): Long {
        val base = t.label?.let { l ->
            val s = labels[l] ?: error("unknown label '$l' (have ${labels.keys})")
            when (t.point) { Point.START -> s.start; Point.ONSET -> s.onset; Point.OFFSET -> s.offset; Point.END -> s.end }
        } ?: 0
        return base + (t.offsetS * SAMPLE_RATE).roundToInt().toLong()
    }

    fun ms(t: TimeRef): Int = (frame(t) * 1_000 / SAMPLE_RATE).toInt()

    companion object { const val SAMPLE_RATE = 16_000 }
}

object ReplayAudio {
    /** First and one-past-last sample above ±300 (the clips are clean TTS), as the host replay measures them. */
    fun voiced(c: ShortArray): Pair<Int, Int> {
        val first = c.indexOfFirst { abs(it.toInt()) > 300 }.coerceAtLeast(0)
        val last = c.indexOfLast { abs(it.toInt()) > 300 }.let { if (it < 0) c.size else it + 1 }
        return first to last
    }

    /**
     * The case audio for [voice]: the segments in order, then the cab noise (if any) and the floor added
     * under everything. Seeded, so a case's audio is the same on every run and on the device.
     */
    fun compose(script: ReplayScript, voice: String, clips: ClipSource): ComposedAudio {
        script.recording?.let { return ComposedAudio(Wav.read(it), emptyMap()) }
        val parts = ArrayList<ShortArray>()
        val labels = HashMap<String, LabelSpan>()
        val voicedSpans = ArrayList<IntRange>()
        var at = 0
        for (s in script.audio) {
            val pcm = when (s) {
                is Segment.Quiet -> ShortArray((s.seconds * ComposedAudio.SAMPLE_RATE).roundToInt())
                is Segment.Say -> gain(trimmed(clips.keyword(s.keywordId, voice), s.trim), s.gainDb)
                is Segment.Talk -> gain(trimmed(clips.talk(s.line, voice), s.trim), s.gainDb)
                is Segment.Mark -> ShortArray(0)
            }
            val (on, off) = if (s is Segment.Say || s is Segment.Talk) voiced(pcm) else 0 to pcm.size
            if (s is Segment.Say || s is Segment.Talk) voicedSpans += (at + on) until (at + off)
            s.label?.let { require(labels.put(it, LabelSpan(at, at + on, at + off, at + pcm.size)) == null) { "label '$it' twice" } }
            parts += pcm
            at += pcm.size
        }
        val out = ShortArray(at)
        var p = 0
        parts.forEach { it.copyInto(out, p); p += it.size }

        val rnd = java.util.Random(script.seed)
        val mix = DoubleArray(out.size) { out[it].toDouble() }
        script.cabSnrDb?.let { snr ->
            val speechRms = rms(voicedSpans.flatMap { r -> r.map { out[it].toDouble() } })
            val cab = cabNoise(out.size, rnd)
            val k = speechRms / 10.0.pow(snr / 20) / rms(cab.asList())
            for (i in mix.indices) mix[i] += cab[i] * k
        }
        for (i in mix.indices) mix[i] += rnd.nextGaussian() * script.floorSigma
        return ComposedAudio(ShortArray(mix.size) { mix[it].roundToInt().coerceIn(-32_768, 32_767).toShort() }, labels)
    }

    /**
     * Synthetic truck-cab noise (no field recording yet): diesel firing hum at ~32 Hz and its harmonics
     * with a slow wobble, plus low-passed road rumble. Most of its energy is below 300 Hz, like a cab's.
     */
    fun cabNoise(frames: Int, rnd: java.util.Random): DoubleArray {
        val out = DoubleArray(frames)
        var brown = 0.0
        var road = 0.0
        val sr = ComposedAudio.SAMPLE_RATE.toDouble()
        for (i in 0 until frames) {
            val t = i / sr
            val f0 = 32.0 * (1 + 0.03 * sin(2 * PI * 0.2 * t))
            var hum = 0.0
            for (h in 1..6) hum += sin(2 * PI * f0 * h * t + h) / h
            brown = 0.995 * brown + rnd.nextGaussian()
            road = 0.9 * road + 0.1 * rnd.nextGaussian()
            out[i] = hum * 1.0 + brown * 0.08 + road * 0.6
        }
        return out
    }

    private fun trimmed(pcm: ShortArray, trim: Boolean) = if (!trim) pcm else voiced(pcm).let { (a, b) -> pcm.copyOfRange(a, b) }

    private fun gain(pcm: ShortArray, db: Double): ShortArray {
        if (db == 0.0) return pcm
        val k = 10.0.pow(db / 20)
        return ShortArray(pcm.size) { (pcm[it] * k).roundToInt().coerceIn(-32_768, 32_767).toShort() }
    }

    private fun rms(xs: List<Double>) = if (xs.isEmpty()) 1.0 else sqrt(xs.sumOf { it * it } / xs.size)
}

/** 16-bit PCM mono 16 kHz WAV (as `say --data-format=LEI16@16000` writes it). */
object Wav {
    fun read(f: File): ShortArray {
        require(f.isFile) { "missing $f" }
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157) { "${f.name}: not RIFF/WAVE" }
        b.position(12)
        while (b.remaining() >= 8) {
            val id = b.int; val len = b.int
            if (id == 0x20746d66) { // "fmt "
                val p = b.position()
                require(b.getShort(p).toInt() == 1 && b.getShort(p + 2).toInt() == 1 && b.getInt(p + 4) == 16_000 && b.getShort(p + 14).toInt() == 16) {
                    "${f.name}: need PCM16 mono 16 kHz"
                }
            }
            if (id == 0x61746164) return ShortArray(len / 2).also { b.asShortBuffer().get(it) } // "data"
            b.position(b.position() + len + (len and 1))
        }
        error("${f.name}: no data chunk")
    }
}
