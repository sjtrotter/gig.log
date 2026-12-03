package cloud.trotter.log.gig.domain.model.event.payload

import kotlinx.serialization.Serializable

/** One delivery the tie answer's preview gave the offer's estimate (#1606): a record of what the sheet showed. */
@Serializable
data class OfferTieLine(
    /** `delivery_records` PK. */
    val deliveryEventSequenceId: Long,
    /** The pay the preview showed, in cents; null when the delivery had none. */
    val priorPayCents: Long?,
    val priorPayBasis: String,
    /** This delivery's share of the offer's quoted pay, in cents. */
    val newPayCents: Long,
)

/**
 * `OFFER_TIE_ANSWERED` (#1606): the dasher's statement that the work of job [jobId] came from the offer whose closing
 * event is [offerEventSequenceId], one of the offers that tied on it. [lines] record the preview; the projector derives
 * its own and never gates on them. PII: the app's own ids and cents only.
 */
@Serializable
data class OfferTieAnsweredPayload(
    val sessionId: String,
    val jobId: String,
    val offerEventSequenceId: Long,
    val lines: List<OfferTieLine> = emptyList(),
) : AppEventPayload

/** `OFFER_TIE_ANSWER_UNDONE` (#1606): takes back the answer that linked offer [offerEventSequenceId] to job [jobId]. */
@Serializable
data class OfferTieAnswerUndonePayload(
    val sessionId: String,
    val jobId: String,
    val offerEventSequenceId: Long,
) : AppEventPayload
