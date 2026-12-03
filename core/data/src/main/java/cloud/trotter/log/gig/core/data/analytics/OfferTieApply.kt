package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.core.database.analytics.ReceiptMatchDao
import cloud.trotter.log.gig.core.database.event.AppEventDao
import cloud.trotter.log.gig.domain.analytics.OfferTieAnswerFold
import cloud.trotter.log.gig.domain.analytics.OfferTieUndoFold
import cloud.trotter.log.gig.domain.analytics.timeline.OfferTie
import cloud.trotter.log.gig.domain.model.event.AppEventType
import timber.log.Timber

private const val TAG = "Projector"

/**
 * #1606: apply the dasher's tie answer and its undo inside the projector's batch transaction, in event order. No table
 * of its own: the answer lives on the rows it changes, and the undo derives what to take back ([OfferTie]).
 *
 * **Answer.** All or nothing; every check runs before any write. The offer row exists, is of the shift, and is still a
 * candidate for the job ([OfferTie.isCandidate]); no offer of the shift already answers the job. Writes: the offer row's
 * `outcome` becomes `OFFER_ACCEPTED` and its `linkedJobId` the job (the original outcome stays in the log as the row's
 * source event); the job's deliveries take the offer's estimate exactly as [OfferTie.plan] previews it, read from the
 * shift's rows sequenced before the answer (the #1517 batch-boundary rule). The payload's lines are a record of what
 * the sheet showed, never a gate: a difference is a WARN. A second write of one Confirm finds the offer accepted and
 * is a counted skip.
 *
 * **Undo.** The offer row still answers the job ([OfferTie.answers], which reads its source event: a not-taken or
 * declined offer), and no receipt match row names a delivery of the job ([OfferTie.undoBlocked]). Writes: the outcome back to the
 * source event's type, `linkedJobId` and `storeKey` back to null (a not-taken or declined row carries neither; a key
 * only it held is swept), and each estimate the answer left ([OfferTie.estimates]) back to no pay.
 *
 * Every refusal is a counted skip with a WARN of ids only.
 */
internal class OfferTieApply(
    private val analyticsDao: AnalyticsDao,
    private val appEventDao: AppEventDao,
    private val matchDao: ReceiptMatchDao,
    private val storeResolutionRunner: StoreResolutionRunner,
) {

    /** Returns true for a counted skip. */
    suspend fun applyAnswer(fold: OfferTieAnswerFold): Boolean {
        fun refuse(reason: String): Boolean {
            Timber.tag(TAG).w("OFFER_TIE_ANSWERED offer %d job %s refused: %s", fold.offerEventSequenceId, fold.jobId, reason)
            return true
        }
        val row = analyticsDao.offerRecord(fold.offerEventSequenceId) ?: return refuse("offer not found")
        if (row.sessionId != fold.sessionId) return refuse("offer of another shift")
        val offer = row.toTimeline()
        if (!OfferTie.isCandidate(fold.jobId, offer)) return refuse("offer is not open to this job")
        val shiftOffers = analyticsDao.offerRecordsWithSourceInSession(fold.sessionId).map { it.toTimeline() }
        if (shiftOffers.any { OfferTie.answers(fold.jobId, it) }) return refuse("job already answered")

        val entities = analyticsDao.deliveryRecordsInSessionBefore(fold.sessionId, fold.sequenceId).associateBy { it.eventSequenceId }
        val active = matchDao.activeRowsInSession(fold.sessionId).map { it.toActive() }
        val plan = OfferTie.plan(fold.jobId, offer, entities.values.map { it.toDomain() }, active)
        val planned = plan.estimated.associate { it.deliveryEventSequenceId to it.newPayCents!! }
        if (planned != fold.previewCents) {
            Timber.tag(TAG).w("OFFER_TIE_ANSWERED offer %d: %d estimated, preview %d", fold.offerEventSequenceId, planned.size, fold.previewCents.size)
        }

        analyticsDao.upsertOffer(row.copy(outcome = AppEventType.OFFER_ACCEPTED.name, linkedJobId = fold.jobId))
        for ((seq, cents) in planned) analyticsDao.upsertDelivery(DeliveryCorrections.applyOfferEstimate(entities.getValue(seq), cents))
        Timber.tag(TAG).d("OFFER_TIE_ANSWERED offer %d job %s: %d estimated", fold.offerEventSequenceId, fold.jobId, planned.size)
        return false
    }

    /** Returns true for a counted skip. */
    suspend fun applyUndo(fold: OfferTieUndoFold): Boolean {
        fun refuse(reason: String): Boolean {
            Timber.tag(TAG).w("OFFER_TIE_ANSWER_UNDONE offer %d job %s refused: %s", fold.offerEventSequenceId, fold.jobId, reason)
            return true
        }
        val row = analyticsDao.offerRecord(fold.offerEventSequenceId) ?: return refuse("offer not found")
        if (row.sessionId != fold.sessionId) return refuse("offer of another shift")
        val source = appEventDao.eventAt(fold.offerEventSequenceId)?.eventType ?: return refuse("source event not found")
        // The source event's type is the answer's provenance: a pool-accepted offer linked to a job it tied on is no answer.
        if (!OfferTie.answers(fold.jobId, row.toTimeline(source.name))) return refuse("offer does not answer this job")

        val entities = analyticsDao.deliveryRecordsInSessionBefore(fold.sessionId, fold.sequenceId)
        val deliveries = entities.map { it.toDomain() }
        val active = matchDao.activeRowsInSession(fold.sessionId).map { it.toActive() }
        if (OfferTie.undoBlocked(fold.jobId, deliveries, active)) return refuse("a receipt match names a delivery of the job")
        val cleared = OfferTie.estimates(fold.jobId, deliveries, active).map { it.eventSequenceId }.toSet()

        analyticsDao.upsertOffer(row.copy(outcome = source.name, linkedJobId = null, storeKey = null))
        row.storeKey?.let { storeResolutionRunner.deleteStoreIfUnreferenced(it) }
        entities.filter { it.eventSequenceId in cleared }.forEach { analyticsDao.upsertDelivery(DeliveryCorrections.clearEstimate(it)) }
        Timber.tag(TAG).d("OFFER_TIE_ANSWER_UNDONE offer %d job %s: %d estimates removed", fold.offerEventSequenceId, fold.jobId, cleared.size)
        return false
    }
}
