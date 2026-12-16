package fieldvoice.sync.upload

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.SessionFileStore.Withdrawal
import fieldvoice.storage.db.SessionRepository

/**
 * The worker throws away a Session that capture already closed (red team): it goes to the trash (24 h,
 * then retention purges it) and the server is told, so neither its stored parts nor a missing seal seq are
 * left behind there.
 *
 * - Sealed with a `seal` block → `POST /sessions/{sid}/discard` ([SessionDiscarder]), always, whether or
 *   not any of it uploaded (contract §3). Its manifest and JWS are saved first, outside the package.
 * - Sealed without one (sealed by an older build, or before enrolment and never adopted) → `DELETE
 *   /sessions/{sid}` ([SessionCanceller]) when the server may have it, as for a recording cancelled while
 *   open (capture-sdk's `RoomSessionIndex` does that one).
 *
 * Either way the package is marked withdrawn ([SessionFileStore.markWithdrawn]) before the work is queued:
 * from then on it never uploads again.
 */
class SessionTrash(
    private val repo: SessionRepository,
    private val store: SessionFileStore,
    /** `CancelScheduler.enqueue`. */
    private val cancel: (String) -> Unit,
    /** `DiscardScheduler.enqueue`. */
    private val discard: (String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** True if [id] went to the trash now. A Session capture still has open, or one already there, is left alone. */
    suspend fun trash(id: String): Boolean {
        val before = repo.get(id) ?: return false
        if (before.status !in TRASHABLE) return false
        val sid = SessionId(id)
        val manifest = runCatching { store.readManifest(sid) }.getOrNull()
        val discardable = manifest?.seal != null
        // Saved before the row changes: a death in between leaves a body nobody sends (harmless), never a
        // trashed sealed Session with nothing to send.
        if (discardable) store.savePendingDiscard(sid, SessionFileStore.PendingDiscard(manifest!!, store.signature(sid, manifest)))
        if (!repo.transition(id, TRASHABLE, SessionStatus.TRASHED)) {
            if (discardable) store.clearPendingDiscard(sid)
            return false
        }
        when {
            discardable -> {
                store.markWithdrawn(sid, Withdrawal.DISCARD)
                discard(id)
            }
            before.serverAcked || before.attempts > 0 || before.leaseOwner != null -> {
                store.markWithdrawn(sid, Withdrawal.CANCEL)
                cancel(id)
            }
            else -> log("$id: trashed; the server never saw it")
        }
        return true
    }

    companion object {
        /** Closed by capture (RECORDING and CLOSING are capture's) and not in the trash yet. */
        val TRASHABLE = setOf(
            SessionStatus.SEALED, SessionStatus.UPLOADING, SessionStatus.UPLOADED,
            SessionStatus.RESULT_READY, SessionStatus.REVIEWING, SessionStatus.FAILED,
        )
    }
}
