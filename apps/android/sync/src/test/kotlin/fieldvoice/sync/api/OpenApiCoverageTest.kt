package fieldvoice.sync.api

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The hand-written client is held to schemas/openapi.yaml: every operationId has exactly one client
 * method, and the upload-only client implements exactly the operations that accept the upload scope (12 R5).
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

    /**
     * Implemented ahead of this branch's spec: `cancelSession` (`DELETE /sessions/{sid}`, upload scope, red
     * team) is being added to openapi.yaml with the server change. Once the spec has it, it is checked like
     * every other operation; until then it must at least be an upload-client call.
     */
    private val aheadOfSpec = setOf("cancelSession")

    private fun implemented(type: Class<*>): List<String> =
        type.declaredMethods.mapNotNull { it.getAnnotation(ApiOperation::class.java)?.id }

    @Test fun `spec parses to the T0_7 slice`() {
        assertEquals(16, operations.size, operations.keys.toString()) // 14 + putDraft (T5.17) + postMetrics (T5.18)
    }

    @Test fun `every operation has exactly one client method`() {
        val all = implemented(UploadClient::class.java) + implemented(ReadClient::class.java)
        assertEquals(all.size, all.toSet().size, "duplicate @ApiOperation: $all")
        assertEquals(operations.keys + aheadOfSpec, all.toSet())
    }

    @Test fun `upload client implements exactly the upload-scope operations`() {
        assertEquals(operations.filterValues { it }.keys + aheadOfSpec, implemented(UploadClient::class.java).toSet())
        assertTrue(operations.filterValues { !it }.keys.none { it in implemented(UploadClient::class.java) })
    }
}
