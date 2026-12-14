package fieldvoice.core.model.review

/** One value that differs between the phone's copy ([mine]) and the server's ([theirs]); empty = none. */
data class ConflictDiff(val key: String, val mine: String, val theirs: String)

/**
 * A review revision the server's change stopped (08 §6.5, T4.5): what the worker did ([kind], an outbox
 * kind such as `confirm` or `discard`) to report [reportId], and the values that differ. The UI labels
 * [ConflictDiff.key]s: JSON pointers into the report, `/fields/<name>` per field.
 */
data class RevisionConflict(
    val revisionId: String,
    val reportId: String,
    val kind: String,
    val title: String?,
    val diffs: List<ConflictDiff>,
)
