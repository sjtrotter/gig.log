package cloud.trotter.log.gig.domain.model.event.payload

import kotlinx.serialization.Serializable

/** One delivered drop's share of the accepted quote at its job's close (#1490), in cents. */
@Serializable
data class JobOfferPayLine(
    val taskId: String,
    val cents: Long,
)

/**
 * `JOB_OFFER_PAY_ATTRIBUTED` (#1490): the terminal close's offer-pay attribution for job [jobId], written once per job
 * (`log:JOB_OFFER_PAY_ATTRIBUTED:<jobId>`) after the close's `DELIVERY_COMPLETED`s. A drop minted earlier at a
 * mid-stack PostTask exit with no price keeps its permanent completion key, so the close cannot write it again; this
 * correction lets the projector give that row its planned share. [quoteCents] is the job's accepted quotes summed, the
 * ceiling every automatic estimate of the job must stay within; [lines] are the qualified delivered drops the close
 * priced, with the cents the plan gave each. A machine event, never the dasher's. PII: the app's own ids and cents only.
 */
@Serializable
data class JobOfferPayAttributedPayload(
    val sessionId: String,
    val jobId: String,
    val quoteCents: Long,
    val lines: List<JobOfferPayLine>,
) : AppEventPayload
