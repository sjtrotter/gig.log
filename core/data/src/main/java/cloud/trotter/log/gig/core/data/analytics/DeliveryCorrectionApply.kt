package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.domain.analytics.DeliveryAdjustmentFold
import cloud.trotter.log.gig.domain.analytics.PayAdjustmentFold
import cloud.trotter.log.gig.domain.analytics.ReceiptRepriceFold
import timber.log.Timber

private const val TAG = "Analytics"

/** Applies the projector's by-PK delivery-row corrections (pay edit, delivery edit, receipt re-price) in its batch. */
internal class DeliveryCorrectionApply(
    private val db: GigLogDatabase,
    private val analyticsDao: AnalyticsDao,
    private val storeResolutionRunner: StoreResolutionRunner,
) {

    /** Apply one legacy PAY_ADJUSTMENT by PK. Returns true iff the target row was missing. */
    internal suspend fun applyPayAdjustment(adj: PayAdjustmentFold, occurredAt: Long): Boolean {
        val row = analyticsDao.deliveryRecord(adj.targetEventSequenceId) ?: run {
            // P7: counts only, no payload text.
            Timber.tag(TAG).w("PAY_ADJUSTMENT: target row %d not found", adj.targetEventSequenceId)
            return true
        }
        val outcome = DeliveryCorrections.applyPay(row, adj, occurredAt)
        if (CorrectionFollowUp.PayTipBlockedOnSuspectReceipt in outcome.followUps) {
            Timber.tag(TAG).w(
                "PAY_ADJUSTMENT: pay edit blocked on SUSPECT_FULL_RECEIPT row %d (#653 double-count guard)",
                adj.targetEventSequenceId,
            )
        }
        analyticsDao.upsertDelivery(outcome.row)
        return false
    }

    /** Apply one driver DELIVERY_ADJUSTMENT by PK. Returns true iff the target row was missing. */
    internal suspend fun applyDeliveryAdjustment(adj: DeliveryAdjustmentFold, occurredAt: Long): Boolean {
        val row = analyticsDao.deliveryRecord(adj.targetEventSequenceId) ?: run {
            // P7: counts only, no payload text.
            Timber.tag(TAG).w("DELIVERY_ADJUSTMENT: target row %d not found", adj.targetEventSequenceId)
            return true
        }
        val outcome = DeliveryCorrections.applyDelivery(row, adj, occurredAt)
        for (followUp in outcome.followUps) {
            when (followUp) {
                CorrectionFollowUp.PayTipBlockedOnSuspectReceipt -> {
                    Timber.tag(TAG).w(
                        "DELIVERY_ADJUSTMENT: pay/tip edit blocked on SUSPECT_FULL_RECEIPT row %d (#653 double-count guard)",
                        adj.targetEventSequenceId,
                    )
                }
                CorrectionFollowUp.CashIgnoredOnSessionlessRow -> {
                    Timber.tag(TAG).w(
                        "DELIVERY_ADJUSTMENT: cash tip ignored on null-session row %d (F3 sessionful-cash invariant)",
                        adj.targetEventSequenceId,
                    )
                }
                is CorrectionFollowUp.SweepStoreIfUnreferenced -> Unit
            }
        }
        analyticsDao.upsertDelivery(outcome.row)
        // #906: the rename detached this row; sweep only its prior key in the batch transaction.
        for (followUp in outcome.followUps) {
            if (followUp is CorrectionFollowUp.SweepStoreIfUnreferenced) {
                storeResolutionRunner.deleteStoreIfUnreferenced(followUp.storeKey) // still referenced → kept, silently
            }
        }
        return false
    }

    /** Apply one machine DELIVERY_RECEIPT_REPRICE by (jobId, taskId). Returns true iff skipped. */
    internal suspend fun applyReceiptReprice(adj: ReceiptRepriceFold): Boolean {
        val row = analyticsDao.deliveryRecordByJobTask(adj.jobId, adj.taskId) ?: run {
            // P7: ids only, no payload text.
            Timber.tag(TAG).w(
                "DELIVERY_RECEIPT_REPRICE: no delivery row for job %s task %s", adj.jobId, adj.taskId,
            )
            return true
        }
        // #1601: a row an active match names — the dasher's or a whole-job settlement's — is never re-priced.
        if (db.receiptMatchDao().activeRowCountForDelivery(row.eventSequenceId) > 0) {
            Timber.tag(TAG).w("DELIVERY_RECEIPT_REPRICE: skipped row %d named by an active match", row.eventSequenceId)
            return true
        }
        return when (val outcome = DeliveryCorrections.applyReceiptReprice(row, adj)) {
            is CorrectionOutcome.Skip -> {
                when (outcome.reason) {
                    is RepriceSkip.DriverOwned -> {
                        Timber.tag(TAG).w(
                            "DELIVERY_RECEIPT_REPRICE: skipped driver-owned row %d (basis %s, driverAdjusted=%b)",
                            row.eventSequenceId, row.payBasis, row.driverAdjustedAt != null,
                        )
                    }
                    is RepriceSkip.AlreadyPriced -> {
                        // P7: ids + cents only.
                        Timber.tag(TAG).d(
                            "DELIVERY_RECEIPT_REPRICE: row %d already holds %d¢ — no-op",
                            row.eventSequenceId, Math.round(adj.realizedPay * 100.0),
                        )
                    }
                }
                true
            }
            is CorrectionOutcome.Write -> {
                analyticsDao.upsertDelivery(outcome.row)
                false
            }
        }
    }
}
