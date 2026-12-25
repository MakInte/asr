package fieldvoice.storage

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionDraft
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.SessionRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Puts a finished draft transcript into its Session's package (T5.17) when it is still early enough.
 *
 * The draft is made after the seal (T5.16), and the server keeps the first manifest a finalize sends, so
 * the draft can join only while the row is SEALED: the uploader moves it to UPLOADING, under the same
 * lease, before it reads the manifest for finalize. Taking that lease here means the uploader never reads
 * a half-amended package; it sees [Outcome.ATTACHED]'s manifest or the old one. Once the upload has
 * started, the draft stays on the phone (the review preview still shows it).
 */
class DraftAttacher(private val repo: SessionRepository, private val store: SessionFileStore) {
    enum class Outcome(val wire: String) {
        ATTACHED("attached"),
        /** The uploader holds the Session right now. */
        LEASED("leased"),
        /** The upload has started (or the Session is gone): too late for this manifest. */
        UPLOAD_STARTED("upload_started"),
        /** A hardened Session (manifest `enc`): its draft never leaves the phone in plaintext. */
        HARDENED("hardened"),
    }

    suspend fun attach(id: SessionId, draft: SessionDraft): Outcome {
        if (!repo.acquireLease(id.value, OWNER)) return Outcome.LEASED
        try {
            if (repo.get(id.value)?.status != SessionStatus.SEALED) return Outcome.UPLOAD_STARTED
            store.attachDraft(id, draft) ?: return Outcome.HARDENED
            store.manifestSha256(id)?.let { repo.setManifestSha256(id.value, it) }
            return Outcome.ATTACHED
        } finally {
            withContext(NonCancellable) { repo.releaseLease(id.value, OWNER) }
        }
    }

    companion object {
        const val OWNER = "draft-stt"
    }
}
