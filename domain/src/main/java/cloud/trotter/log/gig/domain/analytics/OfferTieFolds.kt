package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnswerUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnsweredPayload

/** The dasher's tie answer (#1606) as the pure fold reads it; the projector applies it against the stored rows. */
data class OfferTieAnswerFold(
    val sessionId: String,
    val jobId: String,
    val offerEventSequenceId: Long,
    /** The preview's lines: delivery PK to cents. A record; the projector derives its own and compares. */
    val previewCents: Map<Long, Long>,
    /** The event's own sequence id: the apply reads only delivery rows sequenced before it. */
    val sequenceId: Long,
)

/** The dasher's undo of the tie answer that linked [offerEventSequenceId] to [jobId] (#1606). */
data class OfferTieUndoFold(
    val sessionId: String,
    val jobId: String,
    val offerEventSequenceId: Long,
    val sequenceId: Long,
)

/**
 * The `OFFER_TIE_ANSWERED` / `OFFER_TIE_ANSWER_UNDONE` folds (#1606), the [ReceiptMatchFolds] shape: the envelope, the
 * context and the payload name one shift that has ENDED at the event's log position, and the outcome carries no
 * context (no liveness advance, no session re-upsert), so one batch or many give the same answer. Pure.
 */
internal object OfferTieFolds {

    fun foldAnswered(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val p = e.payload as? OfferTieAnsweredPayload
            ?: return FoldOutcome(context = null, skip = "OFFER_TIE_ANSWERED: missing/malformed payload")
        if (!endedShift(e.sessionId, p.sessionId, context)) {
            return FoldOutcome(context = null, skip = "OFFER_TIE_ANSWERED: target shift unknown or not ended at this log position")
        }
        val malformed = p.jobId.isBlank() || p.offerEventSequenceId <= 0 ||
            p.lines.map { it.deliveryEventSequenceId }.distinct().size != p.lines.size ||
            p.lines.any { it.newPayCents < 0 }
        if (malformed) return FoldOutcome(context = null, skip = "OFFER_TIE_ANSWERED: malformed answer")
        return FoldOutcome(
            context = null,
            offerTieAnswer = OfferTieAnswerFold(
                sessionId = p.sessionId,
                jobId = p.jobId,
                offerEventSequenceId = p.offerEventSequenceId,
                previewCents = p.lines.associate { it.deliveryEventSequenceId to it.newPayCents },
                sequenceId = event.sequenceId,
            ),
        )
    }

    fun foldUndone(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val p = e.payload as? OfferTieAnswerUndonePayload
            ?: return FoldOutcome(context = null, skip = "OFFER_TIE_ANSWER_UNDONE: missing/malformed payload")
        if (!endedShift(e.sessionId, p.sessionId, context)) {
            return FoldOutcome(context = null, skip = "OFFER_TIE_ANSWER_UNDONE: target shift unknown or not ended at this log position")
        }
        if (p.jobId.isBlank() || p.offerEventSequenceId <= 0) {
            return FoldOutcome(context = null, skip = "OFFER_TIE_ANSWER_UNDONE: malformed undo")
        }
        return FoldOutcome(
            context = null,
            offerTieUndo = OfferTieUndoFold(p.sessionId, p.jobId, p.offerEventSequenceId, event.sequenceId),
        )
    }

    private fun endedShift(envelope: String?, payload: String, context: SessionFoldContext?): Boolean =
        envelope == payload && context != null && context.sessionId == payload && context.endedAt != null
}
