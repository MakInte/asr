package fieldvoice.capture.sdk.speech

import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.core.model.MonoNanos

/**
 * How soon a message must be said. [URGENT] is a safety alert (a fault ahead, an urgent dispatch): it may
 * cut in between reports, and during one it plays a tone and waits. The rest wait for a free channel, highest first.
 */
enum class SpeechPriority { URGENT, HIGH, NORMAL, LOW }

/**
 * A line the phone says on its own (not the capture state's status lines, which the reducer cues).
 * [key] and [args] are rendered by the player (`fv_say_*`).
 *
 * @param ttlMs how long it stays worth saying after it is offered (a fault ahead is passed in a minute);
 *   null: until said or the shift ends.
 * @param tag a message with the same tag replaces the one queued (a newer ETR line for the same order).
 * @param verboseOnly dropped in quiet mode, like every non-urgent line (04 §1.2).
 */
data class SpeechMessage(
    val key: String,
    val args: Map<String, String> = emptyMap(),
    val priority: SpeechPriority = SpeechPriority.NORMAL,
    val ttlMs: Long? = null,
    val tag: String? = null,
    val verboseOnly: Boolean = true,
)

/** Why the phone can't talk now (Rscribe T7.8); the dispatch board reads them as "busy" (T7.12). */
enum class BusyReason(val wire: String) {
    /** No shift, or one starting or stopping. */
    OFF("off"),
    /** A report is being recorded, closed or sealed: speech would end up in the evidence audio. */
    RECORDING("recording"),
    PAUSED("paused"),
    IN_CALL("in_call"),
    /** The scouter is taking a photo (T7.7). */
    CAMERA("camera"),
    /** The scouter is talking (VAD). */
    SCOUTER_SPEAKING("scouter_speaking"),
    /** Less than the quiet gap since the last report, the last speech or a refractory start. */
    SETTLING("settling"),
    /** The phone is saying something already. */
    PHONE_SPEAKING("phone_speaking"),
    /** A voice review dialog is running (T4.4). */
    REVIEW("review"),
}

/**
 * 08 §6.1's channel rule, shared by every spoken line: Idle for [quietMs], [quietMs] since the scouter
 * last spoke, no call, camera closed. Lifted from `ReviewCoordinator.channelFree` (T7.8).
 */
object SpeechGate {
    fun busy(now: MonoNanos, model: CaptureModel, quietMs: Long): Set<BusyReason> {
        val out = HashSet<BusyReason>()
        val env = model.env
        when (val s = model.state) {
            is CaptureState.Idle -> {
                val quietNs = quietMs * MonoNanos.PER_MS
                val settling = now - s.since < quietNs ||
                    s.refractoryUntil?.let { now < it } == true ||
                    env.lastSpeechEndAt?.let { now - it < quietNs } == true
                if (settling) out += BusyReason.SETTLING
            }
            is CaptureState.Recording, is CaptureState.Closing, is CaptureState.Finalizing -> out += BusyReason.RECORDING
            is CaptureState.Paused -> out += BusyReason.PAUSED
            CaptureState.Off, is CaptureState.Starting, is CaptureState.Stopping -> out += BusyReason.OFF
        }
        if (env.inCall) out += BusyReason.IN_CALL
        if (env.speaking) out += BusyReason.SCOUTER_SPEAKING
        if (env.cameraSince != null) out += BusyReason.CAMERA
        return out
    }

    fun free(now: MonoNanos, model: CaptureModel, quietMs: Long): Boolean = busy(now, model, quietMs).isEmpty()
}

/** What the scheduler asks of the player. */
sealed interface SpeechAction {
    /** Say [message]; report its end with [SpeechScheduler.done] or [SpeechScheduler.failed] and [id]. */
    data class Say(val id: Long, val message: SpeechMessage) : SpeechAction
    /** An urgent message waits for the recording to end: a short tone now, once (never speech). */
    data class Tone(val message: SpeechMessage) : SpeechAction
    /** Not said: `expired`, `quiet_mode`, `replaced`, `failed:<reason>`, `shift_end`. For the log. */
    data class Dropped(val message: SpeechMessage, val reason: String) : SpeechAction
}

/**
 * One queue for every line the phone says on its own (Rscribe T7.8): crew alerts, approach alerts, the
 * briefing, ETR reminders and dispatch messages (T7.17). Voice review keeps its own dialog but shares the
 * gate: it waits while a message plays ([speaking]), and messages wait while it runs (`reviewActive`).
 *
 * - **Gate** ([SpeechGate]): Idle, 2 s after the last speech and state change, no call, camera closed;
 *   and in quiet mode `verboseOnly` lines are dropped.
 * - **Order:** by [SpeechPriority], then oldest first. One line at a time.
 * - **Expiry:** a line whose `ttlMs` ran out is dropped unsaid.
 * - **Urgent** lines skip the quiet gap and cut in ahead of a review dialog (`preemptReview`), but only between
 *   reports (Idle or paused) and never in a call. During a recording they play a tone once and wait: speech
 *   over a recording would be in the evidence audio.
 *
 * Pure and single-threaded (the capture state thread); time comes in with each call.
 */
class SpeechScheduler(private val quietMs: Long = 2_000) {
    private class Queued(val seq: Long, val message: SpeechMessage, val offeredAt: MonoNanos) {
        var toned = false
    }

    private val queue = ArrayList<Queued>()
    private var nextSeq = 1L
    private var nextId = 1L
    private var playing: Pair<Long, SpeechMessage>? = null

    /** A line is being said now. */
    val speaking: Boolean get() = playing != null

    /** Lines waiting. */
    val waiting: Int get() = queue.size

    /** Queue [message]; one with the same tag that is still waiting is replaced. */
    fun offer(now: MonoNanos, message: SpeechMessage): List<SpeechAction> {
        val out = ArrayList<SpeechAction>()
        message.tag?.let { tag ->
            queue.filter { it.message.tag == tag }.forEach {
                queue.remove(it)
                out += SpeechAction.Dropped(it.message, "replaced")
            }
        }
        queue += Queued(nextSeq++, message, now)
        return out
    }

    /** Drop the waiting lines tagged [tag] (an alert cleared, a fault passed). */
    fun withdraw(tag: String): List<SpeechAction> {
        val gone = queue.filter { it.message.tag == tag }
        queue.removeAll(gone.toSet())
        return gone.map { SpeechAction.Dropped(it.message, "withdrawn") }
    }

    /**
     * The heartbeat: drops what expired, then says the next line if the channel lets it.
     * [verbose]: 04 §1.2 verbose mode; [reviewActive]: a review dialog is running or still talking.
     * When the result holds a Say with `preemptReview`, the caller stops the dialog first.
     */
    fun tick(now: MonoNanos, model: CaptureModel, verbose: Boolean, reviewActive: Boolean): Tick {
        val out = ArrayList<SpeechAction>()
        val it = queue.iterator()
        while (it.hasNext()) {
            val q = it.next()
            val expired = q.message.ttlMs?.let { ttl -> now - q.offeredAt >= ttl * MonoNanos.PER_MS } == true
            val quiet = !verbose && q.message.verboseOnly && q.message.priority != SpeechPriority.URGENT
            if (expired || quiet) {
                it.remove()
                out += SpeechAction.Dropped(q.message, if (expired) "expired" else "quiet_mode")
            }
        }
        if (playing != null || queue.isEmpty()) return Tick(out)
        val next = queue.minWith(compareBy<Queued> { it.message.priority.ordinal }.thenBy { it.seq })
        val busy = SpeechGate.busy(now, model, quietMs)
        if (next.message.priority == SpeechPriority.URGENT) {
            val between = busy.none { it == BusyReason.RECORDING || it == BusyReason.OFF || it == BusyReason.IN_CALL }
            if (!between) {
                if (BusyReason.RECORDING in busy && !next.toned) {
                    next.toned = true
                    out += SpeechAction.Tone(next.message)
                }
                return Tick(out)
            }
            return Tick(out + say(next), preemptReview = reviewActive)
        }
        if (busy.isNotEmpty() || reviewActive) return Tick(out)
        return Tick(out + say(next))
    }

    private fun say(q: Queued): SpeechAction.Say {
        queue.remove(q)
        val id = nextId++
        playing = id to q.message
        return SpeechAction.Say(id, q.message)
    }

    /** The player finished line [id]: the line, or null when [id] isn't the one playing. */
    fun done(id: Long): SpeechMessage? {
        val p = playing?.takeIf { it.first == id } ?: return null
        playing = null
        return p.second
    }

    /** Line [id] couldn't be said ([reason] from the player): it is dropped, not tried again. */
    fun failed(id: Long, reason: String): List<SpeechAction> {
        val p = playing?.takeIf { it.first == id } ?: return emptyList()
        playing = null
        return listOf(SpeechAction.Dropped(p.second, "failed:$reason"))
    }

    /** The shift ends: nothing waiting is said. */
    fun clear(): List<SpeechAction> {
        val out = queue.map { SpeechAction.Dropped(it.message, "shift_end") }
        queue.clear()
        playing = null
        return out
    }

    /** Why a line couldn't be said now, for the busy status (T7.12); empty when the phone is free to talk. */
    fun busy(now: MonoNanos, model: CaptureModel, reviewActive: Boolean): Set<BusyReason> =
        SpeechGate.busy(now, model, quietMs).toMutableSet().apply {
            if (playing != null) add(BusyReason.PHONE_SPEAKING)
            if (reviewActive) add(BusyReason.REVIEW)
        }

    /** One heartbeat's actions; [preemptReview]: an urgent line cuts in, so stop the review dialog first. */
    data class Tick(val actions: List<SpeechAction>, val preemptReview: Boolean = false)

    /** How the watchers' lines are queued (T6.14, T6.15, T6.19, T6.35): priority and how long each stays worth saying. */
    companion object {
        fun forWatcher(key: String, args: Map<String, String>): SpeechMessage = when (key) {
            // A fault ahead is a safety alert; about 500 ft at road speed is gone in under a minute.
            "fault_ahead" -> SpeechMessage(key, args, SpeechPriority.URGENT, ttlMs = 45_000)
            "crew_alert" -> SpeechMessage(key, args, SpeechPriority.HIGH, ttlMs = 5 * 60_000)
            "etr_reminder" -> SpeechMessage(key, args, SpeechPriority.NORMAL, ttlMs = 5 * 60_000)
            "briefing" -> SpeechMessage(key, args, SpeechPriority.LOW, ttlMs = 30 * 60_000)
            // T7.17: said in quiet mode too (someone wrote to this scouter); an unsaid one waits in the inbox.
            DISPATCH_MESSAGE -> SpeechMessage(
                key, args,
                if (args[ARG_URGENT] == "true") SpeechPriority.URGENT else SpeechPriority.HIGH,
                ttlMs = if (args[ARG_URGENT] == "true") 15 * 60_000 else 30 * 60_000,
                tag = args[ARG_MESSAGE_ID]?.let(::messageTag),
                verboseOnly = false,
            )
            // Rscribe T8.5: what came of a voice command; said in quiet mode too (the scouter asked for it).
            VOICE_COMMAND -> SpeechMessage(key, args, SpeechPriority.HIGH, ttlMs = 2 * 60_000, verboseOnly = false)
            else -> SpeechMessage(key, args)
        }

        /** A dispatch message (T7.17); args [ARG_MESSAGE_ID], [ARG_URGENT], `from` and `text`. */
        const val DISPATCH_MESSAGE = "dispatch_message"
        const val ARG_MESSAGE_ID = "message_id"
        const val ARG_URGENT = "urgent"

        /** What came of a voice command (Rscribe T8.5); arg `line`, a sentence built by VoiceCommandRunner. */
        const val VOICE_COMMAND = "voice_command"

        fun messageTag(messageId: String) = "message:$messageId"
    }
}
