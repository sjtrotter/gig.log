package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.domain.analytics.JobAcceptMismatchResolver
import cloud.trotter.log.gig.domain.analytics.OfferOutcomeCorrectionFold
import cloud.trotter.log.gig.domain.analytics.OfferReconcileFold
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.OfferOutcomeResolution
import timber.log.Timber

private const val TAG = "Analytics"

/** Applies the projector's #810 accepted-offer orphan resolution (Tier 1 reconcile, Tier 2 correction) in its batch. */
internal class OfferOutcomeApply(
    private val analyticsDao: AnalyticsDao,
) {

    /**
     * #810 B2 Tier 1 — resolve a `JOB_ACCEPT_MISMATCH` orphan from committed store evidence
     * (resolve-from-rows, the #159 pattern). Reads the closing job's accepted `offer_records` (by the
     * payload's offer hashes + session) and its delivered `delivery_records`, runs the pure
     * [JobAcceptMismatchResolver] over their store names, and stamps `UNASSIGNED_INFERRED` on the ONE
     * cross-store orphan it proves. **Any ambiguity is a no-op** (INCONCLUSIVE → Tier 2) — it re-prices
     * nothing and mutates only the new `outcomeResolved` column.
     *
     * **Paging-independence (review F1).** The evidence read is scoped to `eventSequenceId <
     * [mismatchSeq]` — the rows sequenced BEFORE this mismatch event. The state machine now emits
     * `JOB_ACCEPT_MISMATCH` AFTER the closing job's final `DELIVERY_COMPLETED` (both on the same close
     * step; EffectMap review F1), so all of the job's delivered rows sort before the mismatch and this
     * bound is a no-op on today's order — but it makes the reconcile deterministic across page
     * boundaries AND for HISTORICAL logs carrying the OLD (mismatch-first) order: there the closing
     * drop's row is `> mismatchSeq`, excluded, so the evidence is short one store and the mismatch
     * deterministically falls to Tier 2 (fail-null) whether folded incrementally or from-zero.
     *
     * **Missing-evidence guard (review F2).** If ANY delivered row has NO usable store evidence (blank
     * `storeName` AND empty decoded `payoutStoreForms`), the delivered-store set is incomplete and a
     * DELIVERED offer could be mis-stamped as the orphan — so bail to INCONCLUSIVE (Tier 2).
     *
     * Returns true only for the defensive skips (no sessionId / no offer hashes / <2 accepted rows) — an
     * INCONCLUSIVE resolution is a valid processed no-op, not a skip.
     */
    internal suspend fun applyOfferReconcile(fold: OfferReconcileFold, mismatchSeq: Long): Boolean {
        val sid = fold.sessionId ?: run {
            Timber.tag(TAG).w("JOB_ACCEPT_MISMATCH reconcile: job has no sessionId — skipped")
            return true
        }
        if (fold.acceptedOfferHashes.isEmpty()) {
            Timber.tag(TAG).w("JOB_ACCEPT_MISMATCH reconcile: no accepted offer hashes on the mismatch — skipped")
            return true
        }
        val acceptedRows = analyticsDao.offerRecordsByHashes(
            fold.acceptedOfferHashes, sid, AppEventType.OFFER_ACCEPTED.name,
        )
        // Need ≥2 accepted rows to have an orphan to disambiguate (the resolver also guards this).
        if (acceptedRows.size < 2) {
            Timber.tag(TAG).w(
                "JOB_ACCEPT_MISMATCH reconcile: %d accepted offer row(s) found (<2) — skipped",
                acceptedRows.size,
            )
            return true
        }
        // F1: evidence is only the rows sequenced before this mismatch (paging + historical-order safe).
        val deliveredRows = analyticsDao.deliveryRecordsForJob(fold.jobId)
            .filter { it.eventSequenceId < mismatchSeq }
        // F2: a delivered row with NO store evidence would silently shrink the delivered-store set and
        // could make the resolver stamp a DELIVERED offer as the orphan — fail-null to Tier 2 instead.
        val anyEvidenceless = deliveredRows.any {
            it.storeName.isNullOrBlank() && StoreResolutionRunner.decodeForms(it.payoutStoreForms).isEmpty()
        }
        if (anyEvidenceless) return false
        val deliveredForms = deliveredRows.flatMap { row ->
            buildList {
                row.storeName?.let { add(it) }
                addAll(StoreResolutionRunner.decodeForms(row.payoutStoreForms))
            }
        }
        val orphanSeq = JobAcceptMismatchResolver.resolveOrphan(
            acceptedOffers = acceptedRows.map {
                JobAcceptMismatchResolver.AcceptedOffer(it.eventSequenceId, it.merchantName)
            },
            deliveredStoreForms = deliveredForms,
        ) ?: return false // INCONCLUSIVE (same-store tie / multi-unmatched / no evidence) → Tier 2.
        analyticsDao.stampOfferOutcomeResolved(orphanSeq, OfferOutcomeResolution.UNASSIGNED_INFERRED)
        return false
    }

    /**
     * #810 B2 Tier 2 — apply a driver `OFFER_OUTCOME_CORRECTION` by-PK: stamp `offer_records
     * .outcomeResolved` (`UNASSIGNED_ATTESTED`, or null to UNDO), never any frozen estimate column.
     * Returns true iff SKIPPED (a counted skip + PII-safe WARN). Three fail-closed guards: target row
     * exists, it is an ACCEPTED offer (only an accept can be an orphan), and the resolution value is
     * known (`UNASSIGNED_ATTESTED` or null). Because the correction sequences after its target's
     * `OFFER_ACCEPTED`, a from-zero refold reproduces the identical stamp.
     */
    internal suspend fun applyOfferOutcomeCorrection(fold: OfferOutcomeCorrectionFold): Boolean {
        val row = analyticsDao.offerRecord(fold.targetOfferEventSequenceId) ?: run {
            Timber.tag(TAG).w("OFFER_OUTCOME_CORRECTION: target offer row %d not found", fold.targetOfferEventSequenceId)
            return true
        }
        if (row.outcome != AppEventType.OFFER_ACCEPTED.name) {
            Timber.tag(TAG).w(
                "OFFER_OUTCOME_CORRECTION: offer row %d is not an accepted offer — skipped",
                fold.targetOfferEventSequenceId,
            )
            return true
        }
        val resolved = fold.resolvedOutcome
        if (resolved != null && resolved != OfferOutcomeResolution.UNASSIGNED_ATTESTED) {
            Timber.tag(TAG).w(
                "OFFER_OUTCOME_CORRECTION: unknown resolution value for offer row %d — skipped",
                fold.targetOfferEventSequenceId,
            )
            return true
        }
        analyticsDao.stampOfferOutcomeResolved(fold.targetOfferEventSequenceId, resolved)
        return false
    }
}
