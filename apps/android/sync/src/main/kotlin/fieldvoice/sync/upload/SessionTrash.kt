package fieldvoice.sync.upload

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.SessionFileStore.Withdrawal
import fieldvoice.storage.db.SessionPatch
import fieldvoice.storage.db.SessionRepository

/** What [SessionTrash.restore] did. */
sealed interface RestoreOutcome {
    /** Back to SEALED: it uploads again (the caller kicks the upload). */
    data object Restored : RestoreOutcome

    /** FAILED, kept on the phone only: the server was told to drop it. [message] is for the worker. */
    data class KeptOnPhone(val message: String) : RestoreOutcome

    /** Nothing changed; [message] says why. */
    data class Refused(val message: String) : RestoreOutcome
}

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
 * from then on it never uploads again. [restore] then keeps it on the phone only: the server has dropped it
 * (or will, the request may be in flight), and every later upload call would answer 409 "abandoned".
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
    /**
     * True if [id] went to the trash now. A Session capture still has open, or one already there, is left
     * alone. Throws `KeyLockedException` for a hardened Session while the phone is locked.
     */
    suspend fun trash(id: String): Boolean {
        val before = repo.get(id) ?: return false
        if (before.status !in TRASHABLE) return false
        val sid = SessionId(id)
        // Throws while a hardened Session's key is locked (T5.7): nothing changes, the caller retries after an
        // unlock. Never guessed as "unsealed", which would pick the DELETE path for a sealed Session.
        val manifest = store.readManifest(sid)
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

    /**
     * Takes [id] out of the trash (within its 24 h). One the server was never told about goes back to SEALED
     * and uploads ([RestoreOutcome.Restored]); one it was asked to cancel or discard becomes FAILED with
     * [KEPT_ON_PHONE] as its error, so the queue shows it as kept here and nothing tries to upload it.
     */
    suspend fun restore(id: String): RestoreOutcome {
        val row = repo.get(id) ?: return RestoreOutcome.Refused(GONE)
        if (row.status != SessionStatus.TRASHED) return RestoreOutcome.Refused("It is not in the trash.")
        val sid = SessionId(id)
        val sealed = try {
            store.isSealed(sid)
        } catch (e: Exception) { // a hardened Session while its key is locked (T5.7)
            return RestoreOutcome.Refused("Unlock the phone, then try again.")
        }
        if (!sealed) return RestoreOutcome.Refused(GONE)
        return if (store.withdrawn(sid) != null) {
            if (repo.transition(id, setOf(SessionStatus.TRASHED), SessionStatus.FAILED, SessionPatch(lastError = KEPT_ON_PHONE))) {
                log("$id: restored on the phone only; the server was told to drop it")
                RestoreOutcome.KeptOnPhone(KEPT_ON_PHONE)
            } else {
                RestoreOutcome.Refused("It is not in the trash.")
            }
        } else if (repo.transition(id, setOf(SessionStatus.TRASHED), SessionStatus.SEALED)) {
            RestoreOutcome.Restored
        } else {
            RestoreOutcome.Refused("It is not in the trash.")
        }
    }

    companion object {
        /** What the queue shows for a Session restored after the server dropped it. */
        const val KEPT_ON_PHONE = "Kept on this phone only: it was cancelled on the server, so it won't be sent."
        private const val GONE = "Nothing of it is left on this phone to restore."

        /** Closed by capture (RECORDING and CLOSING are capture's) and not in the trash yet. */
        val TRASHABLE = setOf(
            SessionStatus.SEALED, SessionStatus.UPLOADING, SessionStatus.UPLOADED,
            SessionStatus.RESULT_READY, SessionStatus.REVIEWING, SessionStatus.FAILED,
        )
    }
}
