package fieldvoice.sync.api

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The hand-written client is held to schemas/openapi.yaml. The server also serves the web console, admin
 * tools and GIS clients, so the phone implements a named slice of it ([PHONE]): each of those operations
 * exists in the spec and has exactly one client method, and the upload-only client implements exactly the
 * upload-scope operations of the slice (12 R5). Every other upload-scope operation is in [UPLOAD_NOT_ON_PHONE],
 * so a new upload-scope operation can't go unnoticed.
 */
class OpenApiCoverageTest {
    private val spec = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
        .resolve("openapi.yaml").readText()

    /**
     * operationId → accepts the upload-only token. Each operation's `security` follows its operationId;
     * `security: []` (no credential, only the attestation challenge, T5.3) is a read-client call.
     */
    private val operations: Map<String, Boolean> = run {
        val ids = Regex("""^\s+operationId:\s*(\w+)\s*$""", RegexOption.MULTILINE).findAll(spec).toList()
        ids.mapIndexed { i, m ->
            val block = spec.substring(m.range.last, ids.getOrNull(i + 1)?.range?.first ?: spec.length)
            if (Regex("""^\s+security: \[]\s*$""", RegexOption.MULTILINE).find(block) != null) return@mapIndexed m.groupValues[1] to false
            val security = Regex("""security:\s*\n((?:\s+- oidc: \[\w+]\s*\n)+)""").find(block)
                ?: error("${m.groupValues[1]}: no security block after operationId")
            m.groupValues[1] to security.groupValues[1].contains("oidc: [upload]")
        }.toMap()
    }

    private fun implemented(type: Class<*>): List<String> =
        type.declaredMethods.mapNotNull { it.getAnnotation(ApiOperation::class.java)?.id }

    @Test fun `the phone's operations are all in the spec`() {
        assertEquals(emptySet(), PHONE - operations.keys, "the phone names operations the server doesn't have")
        assertTrue(operations.getValue("discardSession"), "discardSession takes the upload scope")
    }

    @Test fun `every phone operation has exactly one client method, and nothing else has one`() {
        val all = implemented(UploadClient::class.java) + implemented(ReadClient::class.java)
        assertEquals(all.size, all.toSet().size, "duplicate @ApiOperation: $all")
        assertEquals(PHONE, all.toSet())
    }

    @Test fun `upload client implements exactly the phone's upload-scope operations`() {
        assertEquals(PHONE.filter { operations.getValue(it) }.toSet(), implemented(UploadClient::class.java).toSet())
        assertTrue(implemented(ReadClient::class.java).none { operations.getValue(it) }, "an upload-scope operation is on the read client")
    }

    @Test fun `every upload-scope operation is on the phone or named as not yet`() {
        val upload = operations.filterValues { it }.keys
        assertEquals(upload - PHONE, UPLOAD_NOT_ON_PHONE)
    }

    companion object {
        /** What the field app calls. Field features with server APIs but no phone screens yet are absent. */
        val PHONE = setOf(
            // Capture upload (T0.7, T5.17, red team round 2) and the result fetch (T4.2).
            "putSession", "cancelSession", "getSession", "putChunk", "headChunk", "putEvents", "putPartialEvents",
            "putDraft", "discardSession", "finalizeSession", "getSessionResult",
            // Device registration (T2.5, T5.3), the location trail, the event stream (plan 0.4).
            "getAttestationChallenge", "registerDevice", "putTrailBatch", "streamDeviceEvents",
            // The effective settings, signed (plan 0.6): shift_trail_upload (SEC-29).
            "getConfig",
            // Review (T4.3), phone metrics (T5.18), "Report a problem" (T6.21), the fault map (T6.6).
            "confirmReport", "reviseReport", "postMetrics", "postSupportTicket", "listSupportTickets",
            "createHazardFlag", "listHazardFlags", "getHazardFlag", "transitionHazardFlag",
            // Photos (T6.10), alerts from other crews (T6.15).
            "putPhoto", "createCrewAlert", "listCrewAlerts", "clearCrewAlert",
            // The crew's work orders and their ETR (T6.19).
            "listWorkOrders", "updateWorkOrder", "getGuideManifest", "getGuideContent", "getBriefing", "enrolGuest",
            // The catalogue behind the damage checklist and severity form (Rscribe T8.2).
            "getCatalogue", "listTileLayers", "getBasemap", "listPatrolZones",
            // The scouter's transcript check (Rscribe T7.6).
            "getSessionTranscript", "submitSession",
            // The scouter's state for the dashboard (Rscribe T7.12).
            "putScouterState",
            // Dispatch messages: the inbox and its receipts (Rscribe T7.17).
            "listDeviceMessages", "postMessageReceipt",
            // Nearby assets for the review screen's picker (Rscribe T8.1).
            "listAssets",
            // The in-app update check (Rscribe T8.11).
            "getAppRelease", "getAppReleaseApk",
        )

        /** Upload-scope operations the phone doesn't call yet. */
        val UPLOAD_NOT_ON_PHONE = emptySet<String>()
    }
}
