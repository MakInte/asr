package fieldvoice.capture.sdk.feedback

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One voice that says the phone's lines (Rscribe T7.9): the system engine with an offline voice
 * ([SystemLineVoice]) or the app's bundled one ([BundledLineVoice]). [AndroidFeedback] picks which.
 * [say] runs on the feedback thread and returns when the line ends; [stop] cuts it from any thread.
 */
internal interface LineVoice {
    val source: VoiceSource
    /** What the telemetry names the voice by (the system voice's name, or the bundled model's id). */
    val name: String

    /**
     * Says [text]; [progress] gets the offset in [text] of each word as it starts (0 first). [scoLeadMs] of
     * silence goes first (an SCO link clips the start). Gives up after [timeoutMs]. [cut] is polled: true stops
     * the line (a barge-in that came between the caller's last check and the start of the line).
     */
    fun say(text: String, utterance: String, scoLeadMs: Int, timeoutMs: Long, cut: () -> Boolean, progress: (Int) -> Unit): Outcome

    fun stop()

    fun release()

    enum class Outcome(val reason: String) { DONE("done"), STOPPED("stopped"), ERROR("tts_error"), TIMEOUT("tts_timeout") }
}

/** The system TextToSpeech engine, set to an offline voice ([OfflineVoice.pick]); never a network one. */
internal class SystemLineVoice(private val tts: TextToSpeech, voice: Voice) : LineVoice {
    override val source = VoiceSource.SYSTEM
    override val name: String = voice.name

    override fun say(text: String, utterance: String, scoLeadMs: Int, timeoutMs: Long, cut: () -> Boolean, progress: (Int) -> Unit): LineVoice.Outcome {
        val end = CountDownLatch(1)
        var outcome = LineVoice.Outcome.STOPPED
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(uid: String?) { if (uid == utterance) progress(0) }
            override fun onRangeStart(uid: String?, start: Int, end: Int, frame: Int) { if (uid == utterance && start > 0) progress(start) }
            override fun onDone(uid: String?) { if (uid == utterance) { outcome = LineVoice.Outcome.DONE; end.countDown() } }
            override fun onStop(uid: String?, interrupted: Boolean) { if (uid == utterance || uid == SCO_LEAD) end.countDown() }
            @Deprecated("Deprecated in Java") override fun onError(uid: String?) { if (uid == utterance) { outcome = LineVoice.Outcome.ERROR; end.countDown() } }
            override fun onError(uid: String?, code: Int) { if (uid == utterance) { outcome = LineVoice.Outcome.ERROR; end.countDown() } }
        })
        if (scoLeadMs > 0) tts.playSilentUtterance(scoLeadMs.toLong(), TextToSpeech.QUEUE_ADD, SCO_LEAD)
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), utterance) != TextToSpeech.SUCCESS) return LineVoice.Outcome.ERROR
        if (cut()) tts.stop() // cut between the caller's check and speak()
        if (!end.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            tts.stop()
            return LineVoice.Outcome.TIMEOUT
        }
        return outcome
    }

    override fun stop() { tts.stop() }

    override fun release() { tts.shutdown() }

    companion object {
        const val SCO_LEAD = "fv-sco-lead"

        /** [Voice] as the picker sees it. */
        fun info(v: Voice) = VoiceInfo(
            name = v.name,
            language = v.locale.language,
            country = v.locale.country,
            networkRequired = v.isNetworkConnectionRequired,
            notInstalled = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in v.features.orEmpty(),
            quality = v.quality,
            latency = v.latency,
        )
    }
}

/**
 * The bundled voice: [BundledVoice.MODEL] through sherpa-onnx (already in the APK for the wake word), on the
 * phone's CPU. The model loads on first use (≈ 1–3 s) and stays loaded until [release].
 *
 * The line is said a sentence at a time ([SpokenText.sentences]): a sentence is synthesized, then written to a
 * streaming AudioTrack in 100 ms pieces while the next one is synthesized (so only the first one's synthesis is
 * a wait); word starts are reported as their share of the sentence's audio is written. [stop] takes effect at
 * the next piece. The model runs only on its own [synth] thread, so a synthesis left running by a cut line can't
 * overlap the next or [release].
 */
internal class BundledLineVoice(
    private val files: BundledVoice.Files,
    private val attrs: AudioAttributes,
    private val log: (String, Map<String, Any?>) -> Unit,
) : LineVoice {
    override val source = VoiceSource.BUNDLED
    override val name: String = BundledVoice.MODEL
    private var tts: OfflineTts? = null
    @Volatile private var stopped = false
    private val synth = Executors.newSingleThreadExecutor { r -> Thread(r, "fv-tts-bundled") }

    /** Loads the model (feedback thread); false if it can't be. */
    fun load(): Boolean {
        if (tts != null) return true
        val t0 = System.nanoTime()
        tts = try {
            OfflineTts(
                assetManager = null,
                config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        kitten = OfflineTtsKittenModelConfig(
                            model = files.model.path, voices = files.voices.path, tokens = files.tokens.path,
                            lexicon = files.lexicons,
                        ),
                        numThreads = BundledVoice.THREADS,
                        debug = false,
                    ),
                ),
            )
        } catch (t: Throwable) {
            log("tts_bundled_load_failed", mapOf("error" to t.javaClass.simpleName))
            null
        }
        log("tts_bundled_loaded", mapOf("ok" to (tts != null), "ms" to (System.nanoTime() - t0) / 1_000_000))
        return tts != null
    }

    override fun say(text: String, utterance: String, scoLeadMs: Int, timeoutMs: Long, cut: () -> Boolean, progress: (Int) -> Unit): LineVoice.Outcome {
        stopped = false
        val halted = { stopped || cut() }
        if (synth.isShutdown || !load()) return LineVoice.Outcome.ERROR
        val engine = tts!!
        val rate = engine.sampleRate()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        val piece = rate / 10
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf, rate / 4 * 4))
            .build()
        var written = 0L
        var firstWord = true
        try {
            track.play()
            if (scoLeadMs > 0) written += write(track, FloatArray(rate * scoLeadMs / 1000))
            val sentences = SpokenText.sentences(text)
            val t0 = System.nanoTime()
            fun start(i: Int): Future<FloatArray>? =
                if (i < sentences.size) synth.submit<FloatArray> { engine.generate(SpokenText.join(sentences[i]), BundledVoice.SPEAKER, 1.0f).samples } else null
            pending = start(0)
            for ((i, sentence) in sentences.withIndex()) {
                if (halted()) return abort(track)
                val samples = try {
                    // Polls, so a stop or cut isn't held up by the synthesis.
                    var got: FloatArray? = null
                    while (got == null) {
                        if (halted()) return abort(track)
                        if (System.nanoTime() > deadline) return abort(track, LineVoice.Outcome.TIMEOUT)
                        got = try { pending!!.get(DRAIN_POLL_MS, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { null }
                    }
                    got
                } catch (e: ExecutionException) {
                    log("tts_bundled_failed", mapOf("error" to (e.cause ?: e).javaClass.simpleName))
                    return abort(track, LineVoice.Outcome.ERROR)
                }
                if (samples.isEmpty()) return abort(track, LineVoice.Outcome.ERROR)
                if (i == 0) log("tts_bundled_first_audio", mapOf("synth_ms" to (System.nanoTime() - t0) / 1_000_000, "chars" to SpokenText.join(sentence).length))
                pending = start(i + 1)
                // Where each word starts in this sentence's audio: its share of the spoken characters.
                val starts = wordStarts(sentence, samples.size)
                var next = 0
                var at = 0
                while (at < samples.size) {
                    if (halted()) return abort(track)
                    while (next < starts.size && starts[next].first <= at) {
                        val offset = starts[next].second
                        if (firstWord) { progress(0); firstWord = false } else if (offset > 0) progress(offset)
                        next++
                    }
                    val n = minOf(piece, samples.size - at)
                    val w = track.write(samples, at, n, AudioTrack.WRITE_BLOCKING)
                    if (w < 0) return abort(track, LineVoice.Outcome.ERROR)
                    at += n
                    written += n
                }
            }
            // MODE_STREAM: stop() plays what was written, then stops. The head position can't tell when: it resets to 0
            // at stop() on some builds (the emulator's API 36 does), so wait out what was still queued by the clock.
            val queued = (written - track.playbackHeadPosition.toLong()).coerceAtLeast(0)
            val drained = System.nanoTime() + (queued * 1_000_000_000L / rate) + DRAIN_SLACK_MS * 1_000_000
            track.stop()
            while (System.nanoTime() < drained && !halted() && System.nanoTime() < deadline) Thread.sleep(DRAIN_POLL_MS)
            return when {
                halted() -> LineVoice.Outcome.STOPPED
                System.nanoTime() >= deadline -> LineVoice.Outcome.TIMEOUT
                else -> LineVoice.Outcome.DONE
            }
        } finally {
            pending?.cancel(false)
            pending = null
            track.release()
        }
    }

    /** The next sentence's synthesis, cancelled (if not started) when the line ends early. */
    private var pending: Future<FloatArray>? = null

    override fun stop() { stopped = true }

    /** On the synthesis thread, after any synthesis still running. */
    override fun release() {
        val engine = tts
        tts = null
        synth.execute { engine?.release() }
        synth.shutdown()
    }

    private fun write(track: AudioTrack, silence: FloatArray): Int = track.write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING).coerceAtLeast(0)

    private fun abort(track: AudioTrack, outcome: LineVoice.Outcome = LineVoice.Outcome.STOPPED): LineVoice.Outcome {
        track.pause()
        track.flush()
        return outcome
    }

    private companion object {
        const val DRAIN_POLL_MS = 20L

        /** Past the queued audio's length, for the mixer's own buffer. */
        const val DRAIN_SLACK_MS = 60L

        /** (sample index, offset in the original line) of each word of [sentence], for [total] samples of audio. */
        fun wordStarts(sentence: List<SpokenText.Span>, total: Int): List<Pair<Int, Int>> {
            val chars = SpokenText.join(sentence).length.coerceAtLeast(1)
            var before = 0
            val out = ArrayList<Pair<Int, Int>>()
            for (s in sentence) {
                if (s.text.first().isLetterOrDigit()) out += (total.toLong() * before / chars).toInt() to s.sourceOffset
                before += s.text.length + 1
            }
            return out
        }
    }
}

/**
 * The bundled voice's files (T7.9): KittenTTS nano 0.8 int8 (Apache-2.0, KittenML) as packaged by sherpa-onnx,
 * sherpa-onnx's US English lexicon, and ours for the words it lacks (`tools/tts-lexicon-extra.txt`: "or", "crossarm",
 * "earbud", …). Like the wake-word and draft STT models they are not in the APK yet: they live
 * under `<noBackupFilesDir>/models/tts/<model>` (tools/fetch-models.sh, tools/push-models.sh) until the pilot's
 * model delivery ships. Without them a phone with no offline system voice falls back to earcons and on-screen text.
 */
object BundledVoice {
    const val MODEL = "kitten-nano-en-v0_8-int8"
    /** Of the model's 8 voices, the one the draft STT understood best (T7.9 eval: evals/tts/report.json). */
    const val SPEAKER = 1
    const val THREADS = 2

    class Files(dir: File) {
        val model = File(dir, "model.int8.onnx")
        val voices = File(dir, "voices.bin")
        val tokens = File(dir, "tokens.txt")
        val lexicon = File(dir, "lexicon-en-us.txt")
        val extraLexicon = File(dir, "lexicon-extra.txt")
        /** Both lexicons, as sherpa-onnx takes them (comma-separated; a later file adds words). */
        val lexicons: String get() = "${lexicon.path},${extraLexicon.path}"
        val all: List<File> get() = listOf(model, voices, tokens, lexicon, extraLexicon)
        fun missing(): List<File> = all.filter { !it.isFile }
    }

    fun dir(models: File): File = File(models, "tts/$MODEL")

    fun files(models: File) = Files(dir(models))

    fun available(models: File): Boolean = files(models).missing().isEmpty()
}
