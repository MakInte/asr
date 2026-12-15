package fieldvoice.core.audio

import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.FramePos
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/** A reader's position in a [PcmRing]; see [PcmRing.Cursor]. */
typealias RingCursor = PcmRing.Cursor

/**
 * The idle audio ring: 16-bit mono PCM at 16 kHz, preallocated, **RAM only** (08 §4.1, 12 R1).
 *
 * One writer (the capture read thread) calls [write]; any number of readers each own a [RingCursor].
 * Positions are absolute [FramePos] within the current [AudioEpoch] and restart at 0 on [startEpoch].
 *
 * Getting audio out:
 * - [openAnalysisCursor] for consumers that look at audio and drop it (KWS, VAD). Their buffers must
 *   never be written to disk, logged or sent anywhere.
 * - [openKeepCursor] for the only path that keeps audio (pre-roll + session chunks). It needs a
 *   [RecordingSession], which only the capture state machine can mint ([RecordingAuthority]).
 *
 * Security (10 §0.1, ADR-0002): this class and everything it reaches is not serialisable, not
 * `Parcelable`, and its `toString` never shows samples. `PcmRingStructureTest` fails the build otherwise,
 * and `checkModuleGraph` keeps `storage` and `sync` from depending on this module.
 *
 * Concurrency: lock-free. The writer announces the frames it is about to overwrite in `reserved`
 * before copying and publishes them in `published` after. A reader copies optimistically, then re-reads
 * `reserved` with an atomic read-modify-write (a full fence) and discards the copy if the writer may
 * have touched those slots meanwhile, which the reader sees as an overrun. The writer never waits.
 */
class PcmRing(
    initialEpoch: AudioEpoch,
    val capacityFrames: Int = DEFAULT_CAPACITY_FRAMES,
) {
    init {
        require(capacityFrames >= 1024 && Integer.bitCount(capacityFrames) == 1) {
            "capacityFrames must be a power of two >= 1024, was $capacityFrames"
        }
    }

    private val mask = capacityFrames - 1
    private val storage = ShortArray(capacityFrames)

    /** Next frame the writer will publish; everything below it is readable unless overwritten. */
    @Volatile private var published = 0L

    /** End of the range the writer is copying into (== [published] when idle). */
    private val reserved = AtomicLong(0L)

    /** Identity token per epoch; cursors hold the one they were opened in. */
    @Volatile private var generation: EpochGeneration = EpochGeneration(initialEpoch)
        private set

    val epoch: AudioEpoch get() = generation.epoch

    /** Next frame to be written. */
    fun writePos(): FramePos = FramePos(published)

    /** Oldest frame still held (`writePos − capacity`, clamped at 0). */
    fun oldest(): FramePos = FramePos(maxOf(0L, published - capacityFrames))

    // ---- Writer (capture thread only) -------------------------------------------------------------

    /** Appends [len] frames. Writer thread only; no allocation, no locking. */
    fun write(src: ShortArray, off: Int = 0, len: Int = src.size - off) {
        require(len in 0..capacityFrames && off >= 0 && off + len <= src.size) { "bad write range" }
        if (len == 0) return
        val start = published
        val end = start + len
        // getAndSet, not set: its acquire half keeps the data stores below from moving above it.
        reserved.getAndSet(end)
        val idx = (start and mask.toLong()).toInt()
        val first = minOf(len, capacityFrames - idx)
        System.arraycopy(src, off, storage, idx, first)
        if (first < len) System.arraycopy(src, off + first, storage, 0, len - first)
        published = end
    }

    /**
     * Starts a new audio epoch: positions restart at 0, old cursors get [EPOCH_ENDED], and the old
     * epoch's samples are zeroed. Writer thread only (or with the writer stopped).
     */
    fun startEpoch(epoch: AudioEpoch) {
        reserved.getAndSet(Long.MAX_VALUE) // in-flight readers fail validation
        generation = EpochGeneration(epoch)
        storage.fill(0)
        published = 0L
        reserved.set(0L)
    }

    /** Zeroes the samples, e.g. when capture stops. Writer thread only. */
    fun wipe() = startEpoch(epoch)

    // ---- Readers --------------------------------------------------------------------------------

    /**
     * A cursor for audio that is looked at and dropped (KWS, VAD). Starts at [from], default the
     * current write position. Its samples must stay in RAM.
     */
    fun openAnalysisCursor(name: String, from: FramePos = writePos()): RingCursor {
        require(from.value >= 0) { "from must be >= 0" }
        return Cursor(name, from.value, session = null)
    }

    /**
     * The only way to keep ring audio: a cursor starting at [RecordingSession.keepFrom] (session start
     * minus the clamped pre-roll). If that frame is already gone, the first read reports an overrun.
     */
    fun openKeepCursor(session: RecordingSession, name: String = "keep"): RingCursor {
        require(session.epoch == epoch) { "session epoch ${session.epoch.index} != ring epoch ${epoch.index}" }
        check(!session.isRevoked) { "session is revoked" }
        return Cursor(name, session.keepFrom.value, session)
    }

    /**
     * Copies frames [from, from+n) into [dst], n ≤ [len] and ≤ what is published. Returns n, [OVERRUN]
     * if any of them were (or may have been) overwritten, or [EPOCH_ENDED].
     */
    private fun copy(gen: EpochGeneration, from: Long, dst: ShortArray, off: Int, len: Int): Int {
        if (generation !== gen) return EPOCH_ENDED
        val wp = published
        if (from > wp) return 0
        if (from < wp - capacityFrames) return OVERRUN
        val n = minOf(len.toLong(), wp - from).toInt()
        val idx = (from and mask.toLong()).toInt()
        val first = minOf(n, capacityFrames - idx)
        System.arraycopy(storage, idx, dst, off, first)
        if (first < n) System.arraycopy(storage, 0, dst, off + first, n - first)
        // Full-fence read: the loads above can't move below it.
        val r = reserved.getAndAdd(0L)
        if (generation !== gen) return EPOCH_ENDED
        if (from < r - capacityFrames) return OVERRUN
        return n
    }

    override fun toString() =
        "PcmRing(epoch=${epoch.index}, writePos=$published, capacity=$capacityFrames)"

    /** Identity object for one epoch; compared by reference. */
    private class EpochGeneration(val epoch: AudioEpoch) {
        override fun toString() = "EpochGeneration(${epoch.index})"
    }

    /**
     * One reader's position in a [PcmRing]. Owned by one thread; [position] may be read from any thread.
     */
    inner class Cursor internal constructor(
        val name: String,
        start: Long,
        private val session: RecordingSession?,
    ) {
        private val gen: EpochGeneration = generation

        init {
            require(session == null || session.epoch == gen.epoch) { "session epoch != ring epoch" }
        }

        @Volatile private var pos: Long = start

        /** Next frame this cursor will read. */
        val position: FramePos get() = FramePos(pos)

        val epoch: AudioEpoch get() = gen.epoch

        /** True if this cursor keeps audio under a [RecordingSession]. */
        val isKeep: Boolean get() = session != null

        /** Frames skipped by the most recent [PcmRing.OVERRUN]. */
        var lastLostFrames: Long = 0L
            private set

        /** Frames skipped by all overruns so far. */
        var totalLostFrames: Long = 0L
            private set

        /** Frames published but not yet read (0 once the epoch has ended). */
        fun available(): Long = if (generation !== gen) 0L else maxOf(0L, published - pos)

        /**
         * Copies up to [len] frames from [position] into [dst] and advances. Returns the number copied
         * (0 if none are ready), or one of [PcmRing.OVERRUN], [PcmRing.EPOCH_ENDED], [PcmRing.REVOKED].
         *
         * On [PcmRing.OVERRUN] the cursor has already jumped forward to a safe point
         * ([PcmRing.oldest] plus a 1/16-ring guard); [lastLostFrames] says how many frames were skipped. The
         * owner reports it as an `Overrun` signal, which becomes a `gap` event with cause `overrun`.
         */
        fun read(dst: ShortArray, off: Int = 0, len: Int = dst.size - off): Int {
            require(len >= 0 && off >= 0 && off + len <= dst.size) { "bad read range" }
            if (session != null && session.isRevoked) return PcmRing.REVOKED
            val from = pos
            val n = copy(gen, from, dst, off, len)
            when {
                n >= 0 -> pos = from + n
                n == PcmRing.OVERRUN && generation !== gen -> return PcmRing.EPOCH_ENDED // reset mid-copy
                n == PcmRing.OVERRUN -> {
                    val target = maxOf(from, published - capacityFrames + capacityFrames / 16)
                    lastLostFrames = target - from
                    totalLostFrames += lastLostFrames
                    pos = target
                }
            }
            return n
        }

        /**
         * Waits until at least [frames] frames are available, the epoch ends, or [timeoutMs] passes.
         * Polls every millisecond, so the writer never has to signal anyone.
         */
        fun awaitAvailable(frames: Int, timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                if (generation !== gen) return false
                if (available() >= frames) return true
                if (System.nanoTime() - deadline >= 0) return false
                LockSupport.parkNanos(POLL_NANOS)
            }
        }

        override fun toString() =
            "RingCursor($name, epoch=${gen.epoch.index}, pos=$pos, keep=$isKeep, lost=$totalLostFrames)"
    }

    companion object {
        private val POLL_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(1)

        const val SAMPLE_RATE: Int = 16_000

        /** 2^17 frames = 8.19 s = 256 KiB (08 §1.3, 12 R1). */
        const val DEFAULT_CAPACITY_FRAMES: Int = 1 shl 17

        /** Read result: the cursor fell behind and skipped frames; see [RingCursor.lastLostFrames]. */
        const val OVERRUN: Int = -1

        /** Read result: the ring moved to a new epoch; open a new cursor. */
        const val EPOCH_ENDED: Int = -2

        /** Read result: the cursor's [RecordingSession] was revoked. */
        const val REVOKED: Int = -3
    }
}
