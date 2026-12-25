package fieldvoice.core.model.session

/**
 * The phone's capture-and-transport status of a Session (08 §3.1). The `report` row tracks the
 * server's interpretation separately. Stored by name in Room, so **never rename a constant** without a
 * migration.
 */
enum class SessionStatus {
    RECORDING, CLOSING, SEALED, UPLOADING, UPLOADED, RESULT_READY, REVIEWING, DONE, TRASHED, FAILED, PURGED;

    val isOpen: Boolean get() = this == RECORDING || this == CLOSING
}

/**
 * Legal status changes (08 §3.1 diagram). `storage`'s compare-and-set `transition()` refuses any
 * `from → to` pair not listed here: an illegal transition is a bug, logged and never forced.
 *
 * Beyond the diagram's main line:
 * - `CLOSING → RECORDING`: "continue" inside the continue window reopens the Session (08 §2.1).
 * - `CLOSING → FAILED`: the sealer found the package unrecoverable. An open Session never goes to
 *   FAILED directly: capture owns RECORDING, so a sync failure while recording waits for the seal.
 * - `UPLOADING → SEALED`: an uploader gives the Session back (e.g. it stopped mid-way without a lease).
 * - `REVIEWING → RESULT_READY`: review deferred ("later").
 * - `TRASHED → SEALED`: restore from trash within 24 h (re-uploads; the server is idempotent).
 * - `TRASHED → FAILED`: restore of a Session the server was already told to cancel or discard (red team):
 *   it can't upload again, so it is kept on the phone only, with the reason in `lastError`.
 * - `FAILED → SEALED`: support retry. `FAILED → TRASHED / PURGED`: the user or retention clears it.
 * - `PURGED` is terminal (tombstone row, 30 days).
 */
object SessionLifecycle {
    private val edges: Map<SessionStatus, Set<SessionStatus>> =
        mapOf(
            SessionStatus.RECORDING to setOf(SessionStatus.CLOSING, SessionStatus.TRASHED),
            SessionStatus.CLOSING to setOf(SessionStatus.RECORDING, SessionStatus.SEALED, SessionStatus.TRASHED, SessionStatus.FAILED),
            SessionStatus.SEALED to setOf(SessionStatus.UPLOADING, SessionStatus.TRASHED, SessionStatus.FAILED),
            SessionStatus.UPLOADING to setOf(SessionStatus.UPLOADED, SessionStatus.SEALED, SessionStatus.TRASHED, SessionStatus.FAILED),
            SessionStatus.UPLOADED to setOf(SessionStatus.RESULT_READY, SessionStatus.TRASHED, SessionStatus.FAILED),
            SessionStatus.RESULT_READY to setOf(SessionStatus.REVIEWING, SessionStatus.DONE, SessionStatus.TRASHED),
            SessionStatus.REVIEWING to setOf(SessionStatus.DONE, SessionStatus.RESULT_READY, SessionStatus.TRASHED),
            SessionStatus.DONE to setOf(SessionStatus.PURGED),
            SessionStatus.TRASHED to setOf(SessionStatus.SEALED, SessionStatus.FAILED, SessionStatus.PURGED),
            SessionStatus.FAILED to setOf(SessionStatus.SEALED, SessionStatus.TRASHED, SessionStatus.PURGED),
            SessionStatus.PURGED to emptySet(),
        ).also { m -> check(m.keys == SessionStatus.entries.toSet()) { "every status needs an entry" } }

    fun next(from: SessionStatus): Set<SessionStatus> = edges.getValue(from)

    fun isLegal(from: SessionStatus, to: SessionStatus): Boolean = to in edges.getValue(from)

    /** Statuses an uploader may push chunks for: chunks stream while RECORDING (08 §3.5). */
    val UPLOADABLE: Set<SessionStatus> = setOf(SessionStatus.RECORDING, SessionStatus.SEALED, SessionStatus.UPLOADING)
}
