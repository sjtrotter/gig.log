package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.analytics.DeliveryRecordEntity
import cloud.trotter.log.gig.domain.analytics.JobOfferPayFold
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.format.Formats

/**
 * #1490: which rows a close attribution ([JobOfferPayFold]) may price, decided over the job's delivery rows sequenced
 * before it. Pure; the projector owns the reads, the writes and the logs.
 *
 * - **Whole-job refusals.** A receipt match names a row of the job, or a row's pay is a receipt's (current or first-fold
 *   basis in [PayBasis.RECEIPT_EVIDENCE]) or the dasher's ([PayBasis.MANUAL], [PayBasis.USER_CORRECTED],
 *   [PayBasis.RECEIPT_MATCHED]): an estimate beside them could count the job's money twice (the #691 no-mixing guard).
 * - **Targets.** A line's row is the job's single row for that task; none (or two) is a missing target. Only an
 *   unpriced machine row is filled: basis [PayBasis.NONE], no pay, no `driverAdjustedAt`, not moved into a shift by the
 *   dasher. Any other row is left as recorded, which is the normal case: the close-out already priced it.
 * - **Ceiling.** The job's existing [PayBasis.OFFER_PAY] estimates plus the fills must not pass the accepted quote;
 *   past it the whole attribution is refused rather than split differently.
 */
internal object CloseEstimateFill {

    sealed interface Plan {
        /** [fills]: each row with the cents it takes. [missing]: the lines' task ids with no single row. */
        data class Write(val fills: List<Pair<DeliveryRecordEntity, Long>>, val missing: List<String>) : Plan

        data class Refuse(val reason: String) : Plan
    }

    private val DRIVER_PAY = setOf(PayBasis.MANUAL, PayBasis.USER_CORRECTED, PayBasis.RECEIPT_MATCHED)

    fun plan(fold: JobOfferPayFold, jobRows: List<DeliveryRecordEntity>, matchedRowIds: Set<Long>): Plan {
        if (jobRows.any { it.eventSequenceId in matchedRowIds }) return Plan.Refuse("a receipt match names a delivery of the job")
        if (jobRows.any { it.payBasis in PayBasis.RECEIPT_EVIDENCE || it.originalPayBasis in PayBasis.RECEIPT_EVIDENCE }) {
            return Plan.Refuse("the job has receipt pay")
        }
        if (jobRows.any { it.payBasis in DRIVER_PAY }) return Plan.Refuse("the dasher set pay on a delivery of the job")

        val byTask = jobRows.groupBy { it.taskId }
        val fills = ArrayList<Pair<DeliveryRecordEntity, Long>>()
        val missing = ArrayList<String>()
        for ((taskId, cents) in fold.lines) {
            val row = byTask[taskId]?.singleOrNull()
            when {
                row == null -> missing += taskId
                unpriced(row) -> fills += row to cents
            }
        }
        val estimated = jobRows.filter { it.payBasis == PayBasis.OFFER_PAY }.sumOf { Formats.cents(it.realizedPay ?: 0.0) }
        if (estimated + fills.sumOf { it.second } > fold.quoteCents) return Plan.Refuse("the estimates would pass the quote")
        return Plan.Write(fills, missing)
    }

    private fun unpriced(row: DeliveryRecordEntity): Boolean =
        row.payBasis == PayBasis.NONE && row.realizedPay == null && row.driverAdjustedAt == null && row.sessionAssigned == 0
}
