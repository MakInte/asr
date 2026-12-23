package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.runtime.VoiceCommandRunner.Outcome
import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.voice.VoiceCommand
import fieldvoice.core.voice.VoiceGrammar
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.api.CrewAlertStatus
import fieldvoice.sync.api.CrewAlertType
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.core.model.review.Severity
import fieldvoice.sync.api.WorkOrder
import fieldvoice.sync.api.WorkOrderFlag
import fieldvoice.sync.api.WorkOrderStatus
import fieldvoice.sync.crewalerts.ReportOutcome
import fieldvoice.sync.faults.MoveOutcome
import fieldvoice.sync.workorders.EtrOutcome
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.VoiceCommandKeywords
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VoiceCommandRunnerTest {
    private val here = 40.0 to -75.0
    private var position: Pair<Double, Double>? = here
    private var orders = listOf<WorkOrder>()
    private var faults = listOf<HazardFlag>()
    private val statusMoves = mutableListOf<Pair<String, WorkOrderStatus>>()
    private val etrs = mutableListOf<Pair<String, Long>>()
    private val faultMoves = mutableListOf<Pair<String, FaultStatus>>()
    private val alerts = mutableListOf<CrewAlertType>()
    private val cameras = mutableListOf<String>()
    private val said = mutableListOf<String>()
    private var statusAnswer: ((WorkOrder, WorkOrderStatus) -> EtrOutcome)? = null
    private var online = true
    private var onScreen = true

    private fun runner() = VoiceCommandRunner(
        orders = { if (!online) throw IOException("no signal"); orders },
        setStatus = { wo, to ->
            statusMoves += wo.id to to
            statusAnswer?.invoke(wo, to) ?: EtrOutcome.Set(wo.copy(status = to, version = wo.version + 1))
        },
        setEtr = { wo, at -> etrs += wo.id to at; EtrOutcome.Set(wo) },
        openFaults = { _, _ -> faults },
        moveFault = { f, to, _, _ -> faultMoves += f.id to to; MoveOutcome.Moved(f.copy(status = to)) },
        alert = { type, lat, lon -> alerts += type; ReportOutcome.Reported(alert(type, lat, lon)) },
        position = { position },
        camera = { cameras += it; onScreen },
        say = { said += it },
        nowUtcMs = { NOW },
    )

    private fun run(c: VoiceCommand, sid: String? = "s1") = runBlocking { runner().run(c, sid) }

    @Test fun `mark in progress moves the crew's only order`() {
        orders = listOf(order("wo1", WorkOrderStatus.ASSIGNED, 40.01))
        assertEquals(Outcome.DONE, run(VoiceCommand.MarkInProgress))
        assertEquals(listOf("wo1" to WorkOrderStatus.IN_PROGRESS), statusMoves)
        assertEquals(listOf("Work order in progress: Broken pole."), said)
    }

    @Test fun `mark fixed on an assigned order goes through in progress, the server's only way to complete`() {
        orders = listOf(order("wo1", WorkOrderStatus.ASSIGNED, 40.01))
        assertEquals(Outcome.DONE, run(VoiceCommand.MarkFixed))
        assertEquals(listOf("wo1" to WorkOrderStatus.IN_PROGRESS, "wo1" to WorkOrderStatus.COMPLETE), statusMoves)
        assertEquals(listOf("Work order complete: Broken pole."), said)
    }

    @Test fun `with several orders the one whose fault is nearest is moved`() {
        orders = listOf(order("far", WorkOrderStatus.IN_PROGRESS, 40.5), order("near", WorkOrderStatus.IN_PROGRESS, 40.001))
        run(VoiceCommand.MarkFixed)
        assertEquals(listOf("near" to WorkOrderStatus.COMPLETE), statusMoves)
    }

    @Test fun `with no fix the most urgent order is moved`() {
        position = null
        orders = listOf(order("first", WorkOrderStatus.IN_PROGRESS, 40.5), order("second", WorkOrderStatus.IN_PROGRESS, 40.001))
        run(VoiceCommand.MarkFixed)
        assertEquals(listOf("first" to WorkOrderStatus.COMPLETE), statusMoves)
    }

    @Test fun `marking an order already in progress changes nothing`() {
        orders = listOf(order("wo1", WorkOrderStatus.IN_PROGRESS, 40.01))
        assertEquals(Outcome.DONE, run(VoiceCommand.MarkInProgress))
        assertEquals(emptyList(), statusMoves)
        assertEquals(listOf("Already in progress: Broken pole."), said)
    }

    @Test fun `a refused or raced move says so and stops`() {
        orders = listOf(order("wo1", WorkOrderStatus.ASSIGNED, 40.01))
        statusAnswer = { _, _ -> EtrOutcome.Changed }
        assertEquals(Outcome.CHANGED, run(VoiceCommand.MarkFixed))
        assertEquals(1, statusMoves.size, "complete isn't tried after in progress failed")
        assertEquals(listOf(VoiceCommandRunner.CHANGED), said)
        said.clear()
        statusAnswer = { _, _ -> EtrOutcome.Refused("conflict") }
        assertEquals(Outcome.REFUSED, run(VoiceCommand.MarkInProgress))
        assertEquals(listOf(VoiceCommandRunner.REFUSED), said)
        said.clear()
        statusAnswer = { _, _ -> EtrOutcome.Failed(ApiFailure.Network(IOException("x"))) }
        assertEquals(Outcome.NEEDS_CONNECTION, run(VoiceCommand.MarkInProgress))
        assertEquals(listOf(VoiceCommandRunner.NEEDS_CONNECTION), said)
    }

    @Test fun `with no work order the nearest open fault within 100 m is moved`() {
        faults = listOf(
            fault("far", 40.0 + 200.0 / 111_195.0, FaultStatus.REPORTED),
            fault("closed", 40.0 + 10.0 / 111_195.0, FaultStatus.REMEDIATED),
            fault("near", 40.0 + 50.0 / 111_195.0, FaultStatus.ASSIGNED),
        )
        assertEquals(Outcome.DONE, run(VoiceCommand.MarkFixed))
        assertEquals(listOf("near" to FaultStatus.REMEDIATED), faultMoves)
        assertEquals(listOf("Broken pole: marked remediated."), said)
        said.clear()
        run(VoiceCommand.MarkInProgress)
        assertEquals("near" to FaultStatus.IN_PROGRESS, faultMoves.last())
        assertEquals(listOf("Broken pole: work started."), said)
    }

    @Test fun `with nothing near, nothing changes and the scouter hears so`() {
        faults = listOf(fault("far", 40.0 + 200.0 / 111_195.0, FaultStatus.REPORTED))
        assertEquals(Outcome.NOTHING_NEAR, run(VoiceCommand.MarkFixed))
        assertEquals(emptyList(), faultMoves)
        assertEquals(listOf(VoiceCommandRunner.NOTHING_NEAR), said)
        said.clear()
        position = null
        assertEquals(Outcome.NO_POSITION, run(VoiceCommand.MarkFixed))
        assertEquals(listOf(VoiceCommandRunner.NO_POSITION), said)
    }

    @Test fun `an ETR is set from now on the crew's order`() {
        orders = listOf(order("wo1", WorkOrderStatus.IN_PROGRESS, 40.01))
        assertEquals(Outcome.DONE, run(VoiceCommand.Etr(120)))
        assertEquals(listOf("wo1" to NOW + 120 * 60_000L), etrs)
        assertEquals(listOf("Restoration estimate set: two hours, for Broken pole."), said)
        said.clear()
        orders = emptyList()
        assertEquals(Outcome.NOTHING_NEAR, run(VoiceCommand.Etr(30)))
        assertEquals(listOf(VoiceCommandRunner.NO_ORDER_FOR_ETR), said)
    }

    @Test fun `alerts are reported where the scouter is`() {
        assertEquals(Outcome.DONE, run(VoiceCommand.Alert(VoiceGrammar.ROADBLOCK)))
        run(VoiceCommand.Alert(VoiceGrammar.FLOODING))
        assertEquals(listOf(CrewAlertType.ROADBLOCK, CrewAlertType.FLOODING), alerts)
        assertEquals(listOf("Road closure sent to the crews near you.", "High water sent to the crews near you."), said)
        position = null
        assertEquals(Outcome.NO_POSITION, run(VoiceCommand.Alert(VoiceGrammar.FLOODING)))
        assertEquals(2, alerts.size)
    }

    @Test fun `take photo opens the camera for the report, and an asset is only noted`() {
        assertEquals(Outcome.DONE, run(VoiceCommand.TakePhoto, "s9"))
        assertEquals(listOf("s9"), cameras)
        assertEquals(Outcome.NO_REPORT, run(VoiceCommand.TakePhoto, null))
        assertEquals(Outcome.NOTED, run(VoiceCommand.Asset("P4417")))
        assertEquals(emptyList(), said)
        onScreen = false
        assertEquals(Outcome.NO_SCREEN, run(VoiceCommand.TakePhoto, "s9"))
        assertEquals(listOf(VoiceCommandRunner.OPEN_THE_APP), said)
    }

    @Test fun `no signal says it needs a connection`() {
        online = false
        assertEquals(Outcome.NEEDS_CONNECTION, run(VoiceCommand.MarkFixed))
        assertEquals(listOf(VoiceCommandRunner.NEEDS_CONNECTION), said)
    }

    @Test fun `no line the runner says holds a keyword phrase`() {
        val phrases = (VoiceCommandKeywords.ALL + PilotKeywordSets.ALL.flatMap { it.keywords }).flatMap { listOf(it.phrase) + it.sounds }.map { it.lowercase() }.toSet()
        val lines = listOf(
            VoiceCommandRunner.NOTHING_NEAR, VoiceCommandRunner.NO_ORDER_FOR_ETR, VoiceCommandRunner.NO_POSITION,
            VoiceCommandRunner.NEEDS_CONNECTION, VoiceCommandRunner.CHANGED, VoiceCommandRunner.REFUSED, VoiceCommandRunner.OPEN_THE_APP,
        ).toMutableList()
        orders = listOf(order("wo1", WorkOrderStatus.ASSIGNED, 40.01))
        run(VoiceCommand.MarkInProgress)
        orders = listOf(order("wo1", WorkOrderStatus.ASSIGNED, 40.01))
        run(VoiceCommand.MarkFixed)
        run(VoiceCommand.MarkInProgress)
        orders = listOf(order("wo1", WorkOrderStatus.IN_PROGRESS, 40.01))
        run(VoiceCommand.MarkInProgress)
        for (m in VoiceGrammar.ETR_MINUTES) run(VoiceCommand.Etr(m))
        run(VoiceCommand.Alert(VoiceGrammar.ROADBLOCK))
        run(VoiceCommand.Alert(VoiceGrammar.FLOODING))
        orders = emptyList()
        faults = listOf(fault("near", 40.0, FaultStatus.REPORTED))
        run(VoiceCommand.MarkFixed)
        run(VoiceCommand.MarkInProgress)
        lines += said
        val words = lines.map { it.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex(" +"), " ") }
        for (l in words) for (p in phrases) assertTrue(" $p " !in " $l ", "\"$l\" holds the keyword \"$p\"")
    }

    private fun order(id: String, status: WorkOrderStatus, lat: Double) = WorkOrder(
        id = id, version = 1, status = status, priority = 1, createdBy = "u", createdAt = "t", updatedAt = "t",
        flags = listOf(WorkOrderFlag("f-$id", "broken_pole", "high", "assigned", GeoPoint("Point", listOf(-75.0, lat)))),
    )

    private fun fault(id: String, lat: Double, status: FaultStatus) = HazardFlag(
        id = id, version = 1, hazardType = "broken_pole", severity = Severity.HIGH, status = status,
        point = GeoPoint("Point", listOf(-75.0, lat)), identifiedBy = "u", createdAt = "t", updatedAt = "t",
    )

    private fun alert(type: CrewAlertType, lat: Double, lon: Double) = CrewAlert(
        id = "a", version = 1, alertType = type, status = CrewAlertStatus.ACTIVE, point = GeoPoint("Point", listOf(lon, lat)),
        createdBy = "u", createdAt = "t", expiresAt = "t",
    )

    private companion object { const val NOW = 1_000_000_000L }
}
