package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayAttributedPayload

/** One validated close attribution (#1490) as the projector applies it against the job's stored rows. */
data class JobOfferPayFold(
    val sessionId: String,
    val jobId: String,
    val quoteCents: Long,
    /** taskId to planned cents, in payload order. */
    val lines: List<Pair<String, Long>>,
    /** The event's own sequence id: the apply reads only delivery rows sequenced before it. */
    val sequenceId: Long,
)

/**
 * The `JOB_OFFER_PAY_ATTRIBUTED` fold (#1490), the `JOB_RECEIPT_SETTLED` shape: a machine correction written while the
 * shift is live, so the target shift must EXIST at this log position, and the outcome carries no context (no liveness
 * advance, no session re-upsert). Every malformed shape is a counted skip: a blank id, a quote of 0 or less, no lines,
 * a blank or repeated task, a negative share, or shares summing past the quote. Pure.
 */
internal object JobOfferPayFolds {

    fun foldAttributed(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val p = e.payload as? JobOfferPayAttributedPayload
            ?: return FoldOutcome(context = null, skip = "JOB_OFFER_PAY_ATTRIBUTED: missing/malformed payload")
        if (e.sessionId != p.sessionId || context == null || context.sessionId != p.sessionId) {
            return FoldOutcome(context = null, skip = "JOB_OFFER_PAY_ATTRIBUTED: target shift unknown at this log position")
        }
        if (!wellFormed(p)) return FoldOutcome(context = null, skip = "JOB_OFFER_PAY_ATTRIBUTED: malformed attribution")
        return FoldOutcome(
            context = null,
            jobOfferPay = JobOfferPayFold(
                sessionId = p.sessionId,
                jobId = p.jobId,
                quoteCents = p.quoteCents,
                lines = p.lines.map { it.taskId to it.cents },
                sequenceId = event.sequenceId,
            ),
        )
    }

    private fun wellFormed(p: JobOfferPayAttributedPayload): Boolean {
        if (p.sessionId.isBlank() || p.jobId.isBlank() || p.quoteCents <= 0 || p.lines.isEmpty()) return false
        if (p.lines.any { it.taskId.isBlank() || it.cents < 0 }) return false
        if (p.lines.map { it.taskId }.distinct().size != p.lines.size) return false
        return p.lines.sumOf { it.cents } <= p.quoteCents
    }
}
