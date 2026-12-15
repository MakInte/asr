package fieldvoice.capture.sdk.kws

import fieldvoice.wakeword.sherpa.KwsBackend
import fieldvoice.wakeword.sherpa.KwsStream
import java.util.concurrent.atomic.AtomicLong

/**
 * The bench sampler's KWS decode count (T1.10, 08 §9.4): a process-wide counter of sherpa `decode()`
 * calls, one per decoded feature chunk, so CPU per decode and decodes per hour (the VAD gate's effect,
 * T3.1) can be read from a battery run. A hook, not a change to the engine: [CountingKwsBackend] wraps
 * any [KwsBackend], and [SherpaAndroidBackend.engine] applies it.
 */
object KwsDecodeCounter {
    private val decodes = AtomicLong()

    val value: Long get() = decodes.get()

    fun increment() {
        decodes.incrementAndGet()
    }
}

/** A [KwsBackend] whose streams count each [KwsStream.decode] in [counter]. */
class CountingKwsBackend(
    private val delegate: KwsBackend,
    private val counter: () -> Unit = KwsDecodeCounter::increment,
) : KwsBackend {
    override fun createStream(keywords: String): KwsStream {
        val s = delegate.createStream(keywords)
        return object : KwsStream by s {
            override fun decode() {
                s.decode()
                counter()
            }
        }
    }

    override fun close() = delegate.close()
}

/** Wraps this backend so its decodes are counted (bench sampler hook). */
fun KwsBackend.counted(counter: () -> Unit = KwsDecodeCounter::increment): KwsBackend = CountingKwsBackend(this, counter)
