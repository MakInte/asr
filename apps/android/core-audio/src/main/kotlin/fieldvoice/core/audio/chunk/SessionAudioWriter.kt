package fieldvoice.core.audio.chunk

import fieldvoice.core.audio.PcmRing
import fieldvoice.core.audio.RecordingSession
import fieldvoice.core.audio.RingCursor

/**
 * Moves a Session's audio from the [PcmRing] into PCM parts: the writer thread (T3) calls [pump]
 * whenever frames are available (or every few hundred ms). Reads only through the keep cursor of a
 * [RecordingSession], so it starts at [RecordingSession.keepFrom] (pre-roll included).
 *
 * - Overrun: the frames are gone; the open part is closed, a new one starts where the cursor jumped
 *   to, and [PumpResult.lostFrames] tells the owner to log a `gap` (cause `overrun`).
 * - Epoch ended or capability revoked: the open part is closed and [PumpResult.stopped] is set. To keep
 *   recording in a new epoch ("continue", read-error restart), call [continueWith] with that epoch's
 *   session; seq numbering carries on.
 * - Session end: [finish] at the end frame (or wherever the audio stopped).
 */
class SessionAudioWriter(
    private val ring: PcmRing,
    session: RecordingSession,
    private val writer: PcmChunkWriter,
    readFrames: Int = 4_096,
) {
    enum class Stop { EPOCH_ENDED, REVOKED }

    /** Frames [fromFrame, fromFrame + frames) of [epoch] were overwritten before the writer read them (→ `gap` cause `overrun`). */
    data class Lost(val epoch: Int, val fromFrame: Long, val frames: Long)

    data class PumpResult(
        val closed: List<ClosedPart>,
        val framesWritten: Long,
        val lostFrames: Long,
        val stopped: Stop?,
        val lost: List<Lost> = emptyList(),
    )

    private val buf = ShortArray(readFrames)
    private var cursor: RingCursor = ring.openKeepCursor(session, "chunk-writer")
    private var stopped: Stop? = null

    init { begin() }

    /** Next frame to be kept (in [cursorEpoch]). */
    val position: Long get() = cursor.position.value
    val cursorEpoch: Int get() = cursor.epoch.index

    /**
     * Writes every available frame below [untilFrame] (exclusive). Never blocks; returns what
     * happened. After a stop it does nothing until [continueWith].
     */
    fun pump(untilFrame: Long = Long.MAX_VALUE): PumpResult {
        if (stopped != null) return PumpResult(emptyList(), 0, 0, stopped)
        val closed = ArrayList<ClosedPart>()
        var written = 0L
        var lost = 0L
        var lostRanges: MutableList<Lost>? = null
        while (true) {
            val room = untilFrame - cursor.position.value
            if (room <= 0) break
            val n = cursor.read(buf, 0, minOf(buf.size.toLong(), room).toInt())
            when {
                n > 0 -> {
                    closed += writer.write(buf, 0, n)
                    written += n
                }
                n == 0 -> break
                n == PcmRing.OVERRUN -> {
                    lost += cursor.lastLostFrames
                    val ranges = lostRanges ?: ArrayList<Lost>().also { lostRanges = it }
                    ranges += Lost(cursor.epoch.index, cursor.position.value - cursor.lastLostFrames, cursor.lastLostFrames)
                    writer.begin(cursor.epoch.index, cursor.position.value)?.let(closed::add)
                }
                else -> {
                    stopped = if (n == PcmRing.REVOKED) Stop.REVOKED else Stop.EPOCH_ENDED
                    writer.endPart()?.let(closed::add)
                    break
                }
            }
        }
        return PumpResult(closed, written, lost, stopped, lostRanges.orEmpty())
    }

    /** Session end: writes what is available below [endFrame] and closes the last (partial) part. */
    fun finish(endFrame: Long = Long.MAX_VALUE): PumpResult {
        val r = pump(endFrame)
        val last = writer.endPart()
        stopped = stopped ?: Stop.REVOKED
        return r.copy(closed = r.closed + listOfNotNull(last), stopped = stopped)
    }

    /** Continues the Session in [session]'s epoch (after [PumpResult.stopped] or to switch early). */
    fun continueWith(session: RecordingSession): ClosedPart? {
        val closed = writer.endPart()
        cursor = ring.openKeepCursor(session, "chunk-writer")
        stopped = null
        begin()
        return closed
    }

    fun syncDurable() = writer.syncDurable()

    private fun begin() {
        writer.begin(cursor.epoch.index, cursor.position.value)
    }
}
