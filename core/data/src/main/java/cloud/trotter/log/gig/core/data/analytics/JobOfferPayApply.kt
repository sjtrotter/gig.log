package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.core.database.analytics.ReceiptMatchDao
import cloud.trotter.log.gig.domain.analytics.JobOfferPayFold
import timber.log.Timber

private const val TAG = "Projector"

/**
 * #1490: apply one close attribution (`JOB_OFFER_PAY_ATTRIBUTED`) inside the projector's batch transaction, in event
 * order. The job's rows sequenced before the event are the input (the #1517 batch-boundary rule), so one batch, many
 * batches and a rebuild agree; [CloseEstimateFill] decides, and each fill is `DeliveryCorrections.applyOfferEstimate`
 * (basis `OFFER_PAY`, net against the row's own frozen cost, every other column kept). A refusal writes nothing; a
 * refusal or a missing target is a counted skip with a WARN of ids only.
 */
internal class JobOfferPayApply(
    private val analyticsDao: AnalyticsDao,
    private val matchDao: ReceiptMatchDao,
) {

    /** Returns true for a counted skip. */
    suspend fun apply(fold: JobOfferPayFold): Boolean {
        val rows = analyticsDao.deliveryRecordsForJob(fold.jobId).filter { it.eventSequenceId < fold.sequenceId }
        val matched = rows.filter { matchDao.activeRowCountForDelivery(it.eventSequenceId) > 0 }
            .mapTo(HashSet()) { it.eventSequenceId }
        return when (val plan = CloseEstimateFill.plan(fold, rows, matched)) {
            is CloseEstimateFill.Plan.Refuse -> {
                Timber.tag(TAG).w("JOB_OFFER_PAY_ATTRIBUTED job %s refused: %s", fold.jobId, plan.reason)
                true
            }
            is CloseEstimateFill.Plan.Write -> {
                plan.fills.forEach { (row, cents) -> analyticsDao.upsertDelivery(DeliveryCorrections.applyOfferEstimate(row, cents)) }
                if (plan.missing.isNotEmpty()) {
                    Timber.tag(TAG).w("JOB_OFFER_PAY_ATTRIBUTED job %s: no single delivery row for task(s) %s", fold.jobId, plan.missing)
                }
                Timber.tag(TAG).d(
                    "JOB_OFFER_PAY_ATTRIBUTED job %s: %d of %d drop(s) filled, %d¢",
                    fold.jobId, plan.fills.size, fold.lines.size, plan.fills.sumOf { it.second },
                )
                plan.missing.isNotEmpty()
            }
        }
    }
}
