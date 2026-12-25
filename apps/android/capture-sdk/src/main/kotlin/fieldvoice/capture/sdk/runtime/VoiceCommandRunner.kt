package fieldvoice.capture.sdk.runtime

import fieldvoice.core.faults.FaultGeo
import fieldvoice.core.voice.VoiceCommand
import fieldvoice.core.voice.VoiceGrammar
import fieldvoice.sync.api.CrewAlertType
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.sync.api.WorkOrder
import fieldvoice.sync.api.WorkOrderStatus
import fieldvoice.sync.crewalerts.ReportOutcome
import fieldvoice.sync.faults.FaultCatalog
import fieldvoice.sync.faults.MoveOutcome
import fieldvoice.sync.workorders.EtrOutcome
import fieldvoice.sync.workorders.WorkOrderRepository

/**
 * Carries out a voice command (Rscribe T8.5, X3) and says what came of it ([say]; through the speech scheduler, so
 * only between reports). Runs off the capture thread: every step may wait on the network.
 *
 * * **The job** (mark in progress, mark fixed, an ETR): the crew's work order: the only active one, else the one
 *   whose faults are nearest the scouter, else the most urgent. Mark fixed on an assigned order goes through in
 *   progress first (the server's crew moves are assigned → in progress → complete). With no work order, mark in
 *   progress and mark fixed move the open fault nearest the scouter, within [FAULT_RADIUS_M]; an ETR needs a work
 *   order.
 * * **Alerts** are reported at the scouter's position; **take photo** asks the app to open the camera for the
 *   report being recorded ([camera]); an **asset** only names what the report is about: the server reads it from
 *   the Session's `voice_command` event, nothing to do here. Android won't open a camera from the background: with the app
 *   off screen the scouter hears to open it.
 *
 * Every line is built here in US English and checked to hold no keyword phrase (VoiceCommandRunnerTest).
 */
class VoiceCommandRunner(
    private val orders: suspend () -> List<WorkOrder>,
    private val setStatus: suspend (WorkOrder, WorkOrderStatus) -> EtrOutcome,
    private val setEtr: suspend (WorkOrder, Long) -> EtrOutcome,
    private val openFaults: suspend (lat: Double, lon: Double) -> List<HazardFlag>,
    private val moveFault: suspend (HazardFlag, FaultStatus, lat: Double, lon: Double) -> MoveOutcome,
    private val alert: suspend (CrewAlertType, lat: Double, lon: Double) -> ReportOutcome,
    /** The last fix, or null without one. */
    private val position: () -> Pair<Double, Double>?,
    /** Opens the camera for the report; false when the app isn't on screen to do it. */
    private val camera: (sessionId: String) -> Boolean,
    private val say: (String) -> Unit,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val log: (String, Map<String, Any?>) -> Unit = { _, _ -> },
) {
    /** What came of a command, for the log and the tests. */
    enum class Outcome { DONE, NOTHING_NEAR, NEEDS_CONNECTION, CHANGED, REFUSED, NO_POSITION, NO_REPORT, NO_SCREEN, NOTED }

    /** [sessionId]: the report being recorded when the command was heard (take photo opens the camera for it). */
    suspend fun run(command: VoiceCommand, sessionId: String?): Outcome {
        val out = try {
            when (command) {
                VoiceCommand.MarkInProgress, VoiceCommand.MarkFixed -> job(command)
                is VoiceCommand.Etr -> etr(command.minutes)
                is VoiceCommand.Alert -> alert(command)
                VoiceCommand.TakePhoto -> when {
                    sessionId == null -> Outcome.NO_REPORT
                    camera(sessionId) -> Outcome.DONE
                    else -> Outcome.NO_SCREEN.also { say(OPEN_THE_APP) }
                }
                is VoiceCommand.Asset -> Outcome.NOTED
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            say(NEEDS_CONNECTION)
            Outcome.NEEDS_CONNECTION
        }
        log("voice_command_run", mapOf("command" to command.wire, "outcome" to out.name.lowercase()))
        return out
    }

    private suspend fun job(c: VoiceCommand): Outcome {
        val here = position()
        val order = pick(orders().filter { it.status.active }, here)
        if (order != null) return moveOrder(order, c == VoiceCommand.MarkFixed)
        if (here == null) return Outcome.NO_POSITION.also { say(NO_POSITION) }
        val (lat, lon) = here
        val fault = openFaults(lat, lon).filter { it.status.open }
            .map { it to FaultGeo.distanceM(lat, lon, it.lat, it.lon) }
            .filter { it.second <= FAULT_RADIUS_M }.minByOrNull { it.second }?.first
            ?: return Outcome.NOTHING_NEAR.also { say(NOTHING_NEAR) }
        val to = if (c == VoiceCommand.MarkFixed) FaultStatus.REMEDIATED else FaultStatus.IN_PROGRESS
        if (fault.status == to) return Outcome.DONE.also { say(faultLine(fault, to)) }
        return when (val r = moveFault(fault, to, lat, lon)) {
            is MoveOutcome.Moved -> Outcome.DONE.also { say(faultLine(r.flag, to)) }
            is MoveOutcome.Changed -> Outcome.CHANGED.also { say(CHANGED) }
            is MoveOutcome.Refused -> Outcome.REFUSED.also { say(REFUSED) }
            is MoveOutcome.Failed -> Outcome.NEEDS_CONNECTION.also { say(NEEDS_CONNECTION) }
        }
    }

    private suspend fun moveOrder(order: WorkOrder, fixed: Boolean): Outcome {
        val label = WorkOrderRepository.label(order)
        if (!fixed && order.status == WorkOrderStatus.IN_PROGRESS) return Outcome.DONE.also { say("Already in progress: $label.") }
        var current = order
        if (current.status != WorkOrderStatus.IN_PROGRESS) {
            when (val r = setStatus(current, WorkOrderStatus.IN_PROGRESS)) {
                is EtrOutcome.Set -> current = r.order
                else -> return failed(r)
            }
            if (!fixed) return Outcome.DONE.also { say("Work order in progress: $label.") }
        }
        return when (val r = setStatus(current, WorkOrderStatus.COMPLETE)) {
            is EtrOutcome.Set -> Outcome.DONE.also { say("Work order complete: $label.") }
            else -> failed(r)
        }
    }

    private suspend fun etr(minutes: Int): Outcome {
        val order = pick(orders().filter { it.status.active }, position()) ?: return Outcome.NOTHING_NEAR.also { say(NO_ORDER_FOR_ETR) }
        return when (val r = setEtr(order, nowUtcMs() + minutes * 60_000L)) {
            is EtrOutcome.Set -> Outcome.DONE.also {
                say("Restoration estimate set: ${VoiceGrammar.durationForms(minutes).first()}, for ${WorkOrderRepository.label(order)}.")
            }
            else -> failed(r)
        }
    }

    private suspend fun alert(c: VoiceCommand.Alert): Outcome {
        val (lat, lon) = position() ?: return Outcome.NO_POSITION.also { say(NO_POSITION) }
        val type = if (c.type == VoiceGrammar.ROADBLOCK) CrewAlertType.ROADBLOCK else CrewAlertType.FLOODING
        return when (alert(type, lat, lon)) {
            is ReportOutcome.Reported -> Outcome.DONE.also {
                say(if (type == CrewAlertType.ROADBLOCK) "Road closure sent to the crews near you." else "High water sent to the crews near you.")
            }
            is ReportOutcome.Failed -> Outcome.NEEDS_CONNECTION.also { say(NEEDS_CONNECTION) }
        }
    }

    private fun failed(r: EtrOutcome): Outcome = when (r) {
        is EtrOutcome.Set -> Outcome.DONE
        EtrOutcome.Changed -> Outcome.CHANGED.also { say(CHANGED) }
        is EtrOutcome.Refused -> Outcome.REFUSED.also { say(REFUSED) }
        is EtrOutcome.Failed -> Outcome.NEEDS_CONNECTION.also { say(NEEDS_CONNECTION) }
    }

    private fun faultLine(f: HazardFlag, to: FaultStatus) =
        FaultCatalog.label(f.hazardType) + if (to == FaultStatus.REMEDIATED) ": marked remediated." else ": work started."

    companion object {
        /** How near an open fault must be for mark in progress or mark fixed to move it, with no work order. */
        const val FAULT_RADIUS_M = 100.0

        const val NOTHING_NEAR = "No work order, and no open fault within 100 meters. Nothing changed."
        const val NO_ORDER_FOR_ETR = "No active work order for a restoration estimate. Nothing changed."
        const val NO_POSITION = "No location yet. Nothing changed."
        const val NEEDS_CONNECTION = "That needs a connection. Nothing changed."
        const val CHANGED = "Someone changed it first. Check the app."
        const val REFUSED = "The server refused that change. Check the app."
        const val OPEN_THE_APP = "Open the app to add a picture."

        /** The crew's order to act on: the only one, else the one with a fault nearest [here], else the first (most urgent). */
        fun pick(orders: List<WorkOrder>, here: Pair<Double, Double>?): WorkOrder? {
            if (orders.size <= 1 || here == null) return orders.firstOrNull()
            val (lat, lon) = here
            return orders.minByOrNull { wo ->
                wo.flags.minOfOrNull { FaultGeo.distanceM(lat, lon, it.point.coordinates[1], it.point.coordinates[0]) } ?: Double.MAX_VALUE
            }
        }
    }
}
