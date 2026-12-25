package fieldvoice.core.model.session

import fieldvoice.core.model.session.SessionStatus.CLOSING
import fieldvoice.core.model.session.SessionStatus.DONE
import fieldvoice.core.model.session.SessionStatus.FAILED
import fieldvoice.core.model.session.SessionStatus.PURGED
import fieldvoice.core.model.session.SessionStatus.RECORDING
import fieldvoice.core.model.session.SessionStatus.SEALED
import fieldvoice.core.model.session.SessionStatus.TRASHED
import fieldvoice.core.model.session.SessionStatus.UPLOADED
import fieldvoice.core.model.session.SessionStatus.UPLOADING
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionLifecycleTest {
    @Test fun `main line of 08 section 3_1 is legal`() {
        val line = SessionStatus.entries.filter { it != TRASHED && it != FAILED }
        line.zipWithNext().forEach { (a, b) -> assertTrue(SessionLifecycle.isLegal(a, b), "$a -> $b") }
    }

    @Test fun `every status is reachable from RECORDING and PURGED is terminal`() {
        val seen = mutableSetOf(RECORDING)
        val todo = ArrayDeque(listOf(RECORDING))
        while (todo.isNotEmpty()) SessionLifecycle.next(todo.removeFirst()).forEach { if (seen.add(it)) todo += it }
        assertEquals(SessionStatus.entries.toSet(), seen)
        assertTrue(SessionLifecycle.next(PURGED).isEmpty())
    }

    @Test fun `no skipping, no self loops, open sessions never fail directly`() {
        SessionStatus.entries.forEach { assertFalse(SessionLifecycle.isLegal(it, it), "$it -> $it") }
        assertFalse(SessionLifecycle.isLegal(RECORDING, SEALED))
        assertFalse(SessionLifecycle.isLegal(SEALED, UPLOADED))
        assertFalse(SessionLifecycle.isLegal(RECORDING, FAILED))
        assertFalse(SessionLifecycle.isLegal(DONE, TRASHED))
        assertFalse(SessionLifecycle.isLegal(PURGED, SEALED))
        assertTrue(SessionLifecycle.isLegal(CLOSING, RECORDING))
        assertTrue(SessionLifecycle.isLegal(TRASHED, SEALED))
        assertTrue(SessionLifecycle.isLegal(TRASHED, FAILED), "restored after the server cancel: kept on the phone")
        assertTrue(SessionLifecycle.isLegal(UPLOADING, SEALED))
    }

    @Test fun `stored names never change`() {
        // Room stores the constant names; renaming one needs a migration (08 §3.4).
        assertEquals(
            "RECORDING,CLOSING,SEALED,UPLOADING,UPLOADED,RESULT_READY,REVIEWING,DONE,TRASHED,FAILED,PURGED",
            SessionStatus.entries.joinToString(",") { it.name },
        )
    }
}
