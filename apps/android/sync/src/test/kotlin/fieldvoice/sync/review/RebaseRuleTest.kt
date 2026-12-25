package fieldvoice.sync.review

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.ReviewState
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ConfirmationAction
import fieldvoice.sync.api.ConfirmationChannel
import fieldvoice.sync.api.ConfirmationRequest
import fieldvoice.sync.api.RevisionOp
import fieldvoice.sync.api.RevisionRequest
import fieldvoice.sync.result.Fixtures
import fieldvoice.sync.review.RebaseRule.Decision
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals

/** 08 §6.5: rebase only when the server's change since the base touches none of the revision's keys. */
class RebaseRuleTest {
    private val base: Report = FieldVoiceJson.decodeFromString(
        ReviewBundle.serializer(), File(Fixtures.dir, "hazard-pin.json").readText(),
    ).reports.single().copy(reviewState = ReviewState.PENDING_REVIEW)

    private val confirm = FieldVoiceJson.encodeToString(ConfirmationRequest.serializer(), ConfirmationRequest(ConfirmationAction.CONFIRM, ConfirmationChannel.VOICE))
    private val cancel = FieldVoiceJson.encodeToString(ConfirmationRequest.serializer(), ConfirmationRequest(ConfirmationAction.CANCEL, ConfirmationChannel.VOICE))

    private fun edit(vararg ops: RevisionOp) = FieldVoiceJson.encodeToString(RevisionRequest.serializer(), RevisionRequest(ops.toList()))

    private fun field(key: String, value: String) = base.copy(fields = JsonObject(base.fields + (key to JsonPrimitive(value))))

    @Test fun `a confirm rebases over changes to what it didn't hear`() {
        val bumped = base.copy(version = base.version + 2, confidence = base.confidence.copy(overall = 0.1), spokenSummary = "reworded")
        assertEquals(Decision.Rebase, RebaseRule.decide(OutboxKind.CONFIRM, confirm, base, bumped))
        assertEquals(Decision.Rebase, RebaseRule.decide(OutboxKind.ESCALATE, confirm, base, bumped.copy(urgent = !base.urgent)))
    }

    @Test fun `a confirm conflicts when the content it agreed to changed`() {
        assertEquals(Decision.Conflict(listOf("/severity")), RebaseRule.decide(OutboxKind.CONFIRM, confirm, base, base.copy(severity = Severity.CRITICAL)))
        assertEquals(Decision.Conflict(listOf("/fields")), RebaseRule.decide(OutboxKind.CONFIRM, confirm, base, field("asset_id", "P-9")))
        assertEquals(Decision.Conflict(listOf("/type", "/title")), RebaseRule.decide(OutboxKind.ESCALATE, confirm, base, base.copy(type = "generic.note@1.0.0", title = "x")))
        assertEquals(Decision.Conflict(listOf("/review_state")), RebaseRule.decide(OutboxKind.CONFIRM, confirm, base, base.copy(reviewState = ReviewState.WITHDRAWN)))
        assertEquals(Decision.Conflict(RebaseRule.CONFIRMED_CONTENT), RebaseRule.decide(OutboxKind.CONFIRM, confirm, null, base), "no base to compare")
    }

    @Test fun `a confirm the report already has is applied`() {
        assertEquals(Decision.AlreadyApplied, RebaseRule.decide(OutboxKind.CONFIRM, confirm, base, base.copy(reviewState = ReviewState.CONFIRMED, severity = Severity.LOW)))
        assertEquals(Decision.AlreadyApplied, RebaseRule.decide(OutboxKind.CONFIRM, confirm, base, base.copy(reviewState = ReviewState.AUTO_ACCEPTED)))
    }

    @Test fun `a discard is about the review state only`() {
        assertEquals(Decision.Rebase, RebaseRule.decide(OutboxKind.DISCARD, cancel, base, base.copy(severity = Severity.CRITICAL)))
        assertEquals(Decision.Rebase, RebaseRule.decide(OutboxKind.DISCARD, cancel, null, base))
        assertEquals(Decision.AlreadyApplied, RebaseRule.decide(OutboxKind.DISCARD, cancel, base, base.copy(reviewState = ReviewState.WITHDRAWN)))
        assertEquals(Decision.Conflict(listOf("/review_state")), RebaseRule.decide(OutboxKind.DISCARD, cancel, base, base.copy(reviewState = ReviewState.CONFIRMED)))
    }

    @Test fun `an edit is about its ops' targets`() {
        val pin = edit(RevisionOp.MovePin(GeoPoint("Point", listOf(-87.6, 41.9))))
        val asset = edit(RevisionOp.SetField("/fields/asset_id", JsonPrimitive("P-1")))
        val other = field("crew_note", "later")
        assertEquals(Decision.Rebase, RebaseRule.decide("field", asset, base, other), "another field changed")
        assertEquals(Decision.Conflict(listOf("/fields/asset_id")), RebaseRule.decide("field", asset, base, field("asset_id", "P-2")))
        assertEquals(Decision.Rebase, RebaseRule.decide("pin", pin, base, base.copy(severity = Severity.CRITICAL)))
        assertEquals(Decision.Conflict(listOf("/location")), RebaseRule.decide("pin", pin, base, base.copy(location = null)))
        assertEquals(Decision.Rebase, RebaseRule.decide("words", edit(RevisionOp.FixWords("t1", 0, 1, 2, "main")), null, base), "the transcript isn't in the report")
        assertEquals(Decision.Conflict(listOf("/review_state")), RebaseRule.decide("pin", pin, base, base.copy(reviewState = ReviewState.WITHDRAWN)))
    }

    @Test fun `what it can't read is a conflict`() {
        assertEquals(Decision.Conflict(listOf(RebaseRule.UNKNOWN)), RebaseRule.decide("slot_audio", "{}", base, base))
        assertEquals(Decision.Conflict(listOf(RebaseRule.UNKNOWN)), RebaseRule.decide("field", "not json", base, base))
    }

    @Test fun `pointers follow RFC 6901`() {
        val doc = FieldVoiceJson.parseToJsonElement("""{"a/b":{"m~n":[1,2]},"z":null}""")
        assertEquals(JsonPrimitive(2), RebaseRule.at(doc, "/a~1b/m~0n/1"))
        assertEquals(null, RebaseRule.at(doc, "/z"))
        assertEquals(null, RebaseRule.at(doc, "/nope/x"))
    }
}
