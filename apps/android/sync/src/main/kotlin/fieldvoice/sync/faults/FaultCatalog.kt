package fieldvoice.sync.faults

import fieldvoice.core.model.review.Severity
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag

/** One hazard or damage code the worker can pick (15 APP-FRM-2's starting values; per-org templates come with T6.17). */
data class HazardKind(val code: String, val label: String, val severity: Severity)

/**
 * The starting fault types and the on-screen moves a worker is offered (plan 14 T6.12, T6.13). Which moves a
 * role may make is the server's call; the phone offers the ones a field crew makes and shows the server's
 * refusal for the rest.
 */
object FaultCatalog {
    val KINDS: List<HazardKind> = listOf(
        HazardKind("wire_down_unguarded", "Wire down, unguarded", Severity.CRITICAL),
        HazardKind("wire_down_guarded", "Wire down, guarded", Severity.HIGH),
        HazardKind("fire_smoke", "Fire or smoke", Severity.CRITICAL),
        HazardKind("blocked_road", "Blocked road", Severity.HIGH),
        HazardKind("flooding", "Flooding", Severity.HIGH),
        HazardKind("broken_pole", "Broken pole", Severity.HIGH),
        HazardKind("crossarm", "Crossarm", Severity.MEDIUM),
        HazardKind("transformer", "Transformer", Severity.HIGH),
        HazardKind("vegetation_contact", "Tree or vegetation", Severity.MEDIUM),
    )

    /** What a fault's code is called on screen and aloud; an unknown code reads as its words. */
    fun label(code: String): String =
        KINDS.firstOrNull { it.code == code }?.label ?: code.replace('_', ' ').replaceFirstChar { it.uppercase() }

    /** The moves offered on a fault's card, in order. */
    fun moves(flag: HazardFlag): List<FaultStatus> = when (flag.status) {
        FaultStatus.REPORTED -> listOfNotNull(FaultStatus.IN_PROGRESS, FaultStatus.REMEDIATED, FaultStatus.CANCELLED.takeIf { flag.identifiedByMe })
        FaultStatus.ASSIGNED -> listOf(FaultStatus.IN_PROGRESS, FaultStatus.REMEDIATED)
        FaultStatus.IN_PROGRESS -> listOf(FaultStatus.REMEDIATED)
        FaultStatus.REMEDIATED, FaultStatus.VERIFIED, FaultStatus.CANCELLED, FaultStatus.DUPLICATE -> emptyList()
    }
}
