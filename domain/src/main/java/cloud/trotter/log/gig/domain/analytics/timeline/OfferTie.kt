package cloud.trotter.log.gig.domain.analytics.timeline

import cloud.trotter.log.gig.domain.analytics.DeliveryRecord
import cloud.trotter.log.gig.domain.analytics.OfferOutcome
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.analytics.receipts.ActiveMatchRow
import cloud.trotter.log.gig.domain.analytics.receipts.PayPreview
import cloud.trotter.log.gig.domain.analytics.receipts.PlannedRow
import cloud.trotter.log.gig.domain.analytics.receipts.ReceiptMatch
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.state.DropPayApportioner

/** What Confirm on "Which offer was this delivery from?" saves (#1606), exactly as the sheet shows it. */
data class OfferTiePlan(
    val jobId: String,
    val offerEventSequenceId: Long,
    /** The job's deliveries that gain the offer's estimate, in display order; empty when pay stays as recorded. */
    val estimated: List<PlannedRow>,
    /** Σ the shift's delivery pay in cents now and after the answer ([PayPreview]). */
    val shiftPayBeforeCents: Long,
    val shiftPayAfterCents: Long,
)

/**
 * The one owner (#1606) of a tie's answer: which offers the dasher may choose for a job the offer pool left unmatched,
 * whether an offer answers it, the pay preview, and what an undo takes back. The sheet, the checks, the timeline and
 * the projector's apply all call these. Pure.
 *
 * Pay. The chosen offer's quoted pay becomes an `OFFER_PAY` estimate on the job's deliveries, split evenly in cents,
 * only when every delivery of the job is open to it: no pay, basis `NONE`, no dasher edit, not moved into the shift by
 * the dasher, named by no receipt match row, and the job carries no offer of its own. Any receipt pay, estimate, match
 * or dasher pay on the job keeps every row as recorded, so an estimate never mixes with real pay on one job (the #691
 * guard) and a dasher-owned row is never overwritten. An add-on quote is never the job's pay, so it adds no estimate.
 * The estimate is the machine's kind (no `driverAdjustedAt`), so a later receipt match replaces it as it would any
 * offer estimate. A receipt match never answers a tie, and a tie answer never matches a receipt.
 */
object OfferTie {

    private val OPEN = setOf(OfferOutcome.NOT_TAKEN, OfferOutcome.DECLINED)

    /** The sheet's order: most recent first. Only a display choice; nothing is pre-selected. */
    val DISPLAY_ORDER: Comparator<TimelineOffer> =
        compareByDescending<TimelineOffer> { it.decidedAt }.thenByDescending { it.eventSequenceId }

    /**
     * An offer the dasher may choose for [jobId]: it tied on the job and is still not taken or, a demoted entry,
     * declined from the confirm sheet, and no job claims it.
     */
    fun isCandidate(jobId: String, offer: TimelineOffer): Boolean =
        jobId in offer.ambiguousJobIds && offer.outcome in OPEN && offer.linkedJobId == null

    fun candidates(jobId: String, offers: List<TimelineOffer>): List<TimelineOffer> =
        offers.filter { isCandidate(jobId, it) }.sortedWith(DISPLAY_ORDER)

    /**
     * [offer] answers [jobId]'s tie: it tied on the job, and it is accepted and linked to that job, and its source event
     * was a not-taken or declined offer, so only a dasher's answer made it accepted. The provenance is load-bearing: an
     * offer the pool accepted keeps its tie list, and store resolution may link it to the job it tied on.
     */
    fun answers(jobId: String, offer: TimelineOffer): Boolean =
        offer.outcome == OfferOutcome.ACCEPTED && offer.sourceOutcome in OPEN && offer.linkedJobId == jobId &&
            jobId in offer.ambiguousJobIds

    /** The preview for choosing [offer] for [jobId]; [deliveries] are the shift's rows, [active] its match rows. */
    fun plan(jobId: String, offer: TimelineOffer, deliveries: List<DeliveryRecord>, active: List<ActiveMatchRow>): OfferTiePlan {
        val payCents = offer.payAmount?.takeIf { it > 0.0 && !ShiftTimeline.isAddOnQuote(offer) }?.let(Formats::cents)
        val rows = if (payCents == null) emptyList() else estimable(jobId, deliveries, active)
        val shares = DropPayApportioner.evenSplitCents(payCents ?: 0L, rows.size)
        val estimated = rows.mapIndexed { i, d -> PlannedRow(d.eventSequenceId, ReceiptMatch.payCents(d), d.payBasis, shares[i]) }
        val before = PayPreview.shiftPayCents(deliveries)
        return OfferTiePlan(jobId, offer.eventSequenceId, estimated, before, PayPreview.afterCents(before, estimated))
    }

    /** The job's rows in the sheet's order when every one is open to the estimate (see the class doc); else empty. */
    fun estimable(jobId: String, deliveries: List<DeliveryRecord>, active: List<ActiveMatchRow>): List<DeliveryRecord> {
        val rows = deliveries.filter { it.jobId == jobId }
        if (rows.isEmpty() || ReceiptMatch.offerCount(jobId, deliveries) > 0) return emptyList()
        val named = active.map { it.deliveryEventSequenceId }.toSet()
        val open = rows.all {
            it.payBasis == PayBasis.NONE && it.realizedPay == null && it.driverAdjustedAt == null && !it.sessionAssigned &&
                it.eventSequenceId !in named
        }
        return if (open) rows.sortedWith(ReceiptMatch.DISPLAY_ORDER) else emptyList()
    }

    /**
     * The estimates an undo of [jobId]'s answer removes: the job's `OFFER_PAY` rows with no dasher edit, not moved into
     * the shift, named by no match row. A job with no offer of its own gets an estimate only from an answer, so these
     * are the answer's; a row the dasher changed since keeps what the dasher wrote. Ascending sequence id.
     */
    fun estimates(jobId: String, deliveries: List<DeliveryRecord>, active: List<ActiveMatchRow>): List<DeliveryRecord> {
        if (ReceiptMatch.offerCount(jobId, deliveries) > 0) return emptyList()
        val named = active.map { it.deliveryEventSequenceId }.toSet()
        return deliveries.filter {
            it.jobId == jobId && it.payBasis == PayBasis.OFFER_PAY && it.driverAdjustedAt == null && !it.sessionAssigned &&
                it.eventSequenceId !in named
        }.sortedBy { it.eventSequenceId }
    }

    /**
     * An undo waits while a receipt match row (the dasher's or the app's settlement) names a delivery of the job: that
     * match's own undo restores the estimate it replaced, which would then outlive the answer.
     */
    fun undoBlocked(jobId: String, deliveries: List<DeliveryRecord>, active: List<ActiveMatchRow>): Boolean {
        val rows = deliveries.filter { it.jobId == jobId }.map { it.eventSequenceId }.toSet()
        return active.any { it.deliveryEventSequenceId in rows }
    }
}
