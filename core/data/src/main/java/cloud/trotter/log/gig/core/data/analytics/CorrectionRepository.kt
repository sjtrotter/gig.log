package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.domain.analytics.SessionMilesRule
import cloud.trotter.log.gig.domain.analytics.SessionReportRule
import cloud.trotter.log.gig.domain.analytics.receipts.ReceiptMatchPlan
import cloud.trotter.log.gig.domain.analytics.timeline.OfferTiePlan
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryAdjustmentPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliverySessionAssignPayload
import cloud.trotter.log.gig.domain.model.event.payload.ManualDeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.ManualDeliveryRemovedPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferOutcomeCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferOutcomeResolution
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnswerUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnsweredPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieLine
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchLine
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchRole
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchedPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionMilesCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionMilesOperation
import cloud.trotter.log.gig.domain.model.event.payload.SessionReportCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionReportOperation
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Write-side entry point for driver corrections (#650/#688) — appends `MANUAL_DELIVERY` /
 * `DELIVERY_ADJUSTMENT` events to the durable `app_events` log. (The legacy `PAY_ADJUSTMENT` event
 * stays fully readable by the fold/projector for history, but the new UI writes only the widened
 * `DELIVERY_ADJUSTMENT`.) Deliberately SEPARATE from the read-side [AnalyticsRepository]
 * (Principle 3 — single responsibility: one repository reads the projected records, another writes the
 * correction events; they never share a code path). Corrections are **events, never destructive edits**:
 * the original capture and its provenance stay in the log; the projector folds the correction on its
 * next `maxSequenceId()` drain and Room invalidation refreshes any reactive UI — there is no manual
 * projector nudge, and no optimistic local mutation.
 *
 * Privacy (P7): the INFO milestones log counts / sequence ids / a `sha256`-free session id only — never
 * the driver-authored note or store text (those are driver-owned local data).
 */
@Singleton
class CorrectionRepository @Inject constructor(
    private val appEventRepo: AppEventRepo,
) {

    /**
     * Append a driver-entered missed delivery (#650). [pay] is required; [tip]/[storeName]/[miles]/[note]
     * are optional driver knowledge. [completedAt] is when the delivery happened (the caller picks an
     * honest default, e.g. the session's end/start). The projector folds it into a `delivery_record`
     * (payBasis `MANUAL`) on its next drain.
     *
     * Validation (#705 F4b — parity with [adjustDelivery], which this method previously lacked
     * entirely): every money/miles value must be **finite** (a non-finite value would reach
     * `AppEventCodec` and throw a `SerializationException`), pay finite > 0, tip/cash/miles finite ≥ 0.
     *
     * [fromOfferEventSequenceId] names the accepted offer the delivery was added from (#1517); the projector
     * stores it on the delivery row after its guards and never rewrites the offer row.
     */
    suspend fun addManualDelivery(
        sessionId: String,
        storeName: String?,
        pay: Double,
        tip: Double?,
        cashTip: Double?,
        completedAt: Long,
        miles: Double?,
        note: String?,
        fromOfferEventSequenceId: Long? = null,
    ) {
        require(pay.isFinite() && pay > 0.0) { "pay must be a finite positive amount" }
        require(tip == null || (tip.isFinite() && tip >= 0.0)) { "tip must be finite and non-negative" }
        require(cashTip == null || (cashTip.isFinite() && cashTip >= 0.0)) { "cashTip must be finite and non-negative" }
        require(miles == null || (miles.isFinite() && miles >= 0.0)) { "miles must be finite and non-negative" }
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.MANUAL_DELIVERY,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = ManualDeliveryPayload(
                    sessionId = sessionId,
                    storeName = storeName,
                    pay = pay,
                    tip = tip,
                    cashTip = cashTip,
                    completedAt = completedAt,
                    miles = miles,
                    note = note,
                    fromOfferEventSequenceId = fromOfferEventSequenceId,
                ),
            ),
        )
        // P7: no note/store text — counts/ids only.
        Timber.tag(TAG).i(
            "MANUAL_DELIVERY appended for session %s (from offer=%b)", sessionId, fromOfferEventSequenceId != null,
        )
    }

    /**
     * Remove a delivery the dasher added by hand (#1517): appends `MANUAL_DELIVERY_REMOVED` naming the MANUAL row
     * [targetEventSequenceId] of shift [sessionId]. The projector deletes the row and lowers the shift's counts, or
     * skips (not a hand-added delivery of that shift, already removed); the `MANUAL_DELIVERY` event stays.
     */
    suspend fun removeManualDelivery(targetEventSequenceId: Long, sessionId: String, note: String? = null) {
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.MANUAL_DELIVERY_REMOVED,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = ManualDeliveryRemovedPayload(targetEventSequenceId, sessionId, note),
            ),
        )
        // P7: no note text, ids only.
        Timber.tag(TAG).i("MANUAL_DELIVERY_REMOVED appended for delivery seq %d", targetEventSequenceId)
    }

    /**
     * Append a driver multi-field edit of an already-recorded delivery (#688) — the widened
     * correction. [targetEventSequenceId] is the PK of the target `delivery_record`; [sessionId] is
     * for attribution/liveness only. Every new-value field is optional (null ⇒ that column is left
     * unchanged); the projector re-applies the target row on its next drain (payBasis → `USER_CORRECTED`
     * only when [newPay] changes, per the never-silent disclosure rule; net recomputed against the row's
     * own frozen cost basis) — the original event stays.
     *
     * Validation: at least one new-value field OR [note] must be non-null (a note-only annotation is
     * valid, #688 F6); money is > 0 where present, tip/cash ≥ 0, miles ≥ 0.
     * Returns the appended sequence id for the HUD undo window.
     */
    suspend fun adjustDelivery(
        targetEventSequenceId: Long,
        sessionId: String?,
        newStoreName: String? = null,
        newPay: Double? = null,
        newTip: Double? = null,
        newCashTip: Double? = null,
        newMiles: Double? = null,
        note: String? = null,
    ): Long {
        require(
            newStoreName != null || newPay != null || newTip != null ||
                newCashTip != null || newMiles != null || note != null,
        ) { "DELIVERY_ADJUSTMENT must change at least one field or carry a note" }
        // Every money/miles value must be FINITE (#705 F4b): a non-finite value (e.g. a pasted `1e999`
        // → `Infinity`) would reach `AppEventCodec` and throw a `SerializationException`.
        require(newPay == null || (newPay.isFinite() && newPay > 0.0)) { "newPay must be a finite positive amount" }
        require(newTip == null || (newTip.isFinite() && newTip >= 0.0)) { "newTip must be finite and non-negative" }
        require(newCashTip == null || (newCashTip.isFinite() && newCashTip >= 0.0)) { "newCashTip must be finite and non-negative" }
        require(newMiles == null || (newMiles.isFinite() && newMiles >= 0.0)) { "newMiles must be finite and non-negative" }
        val sequenceId = appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.DELIVERY_ADJUSTMENT,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = DeliveryAdjustmentPayload(
                    targetEventSequenceId = targetEventSequenceId,
                    sessionId = sessionId,
                    newStoreName = newStoreName,
                    newPay = newPay,
                    newTip = newTip,
                    newCashTip = newCashTip,
                    newMiles = newMiles,
                    note = note,
                ),
            ),
        )
        // P7: no note/store text — counts/ids only.
        Timber.tag(TAG).i("DELIVERY_ADJUSTMENT appended for delivery seq %d", targetEventSequenceId)
        return sequenceId
    }

    /**
     * Append a driver session-(re)attribution of an orphan "(No session)" delivery (#660 piece 2).
     * [targetEventSequenceId] is the PK of the target `delivery_record`; [newSessionId] is the dash to
     * assign it to, or **null to UNASSIGN** it back to the "(No session)" bucket (the undo). The
     * envelope `sessionId` = [newSessionId] (attribution/liveness only, the corrections convention). The
     * projector applies the re-attribution — with its fail-closed guards (movable rows only, real ended
     * target session, platform coherence, cash-bearing-unassign block) — on its next drain; the original
     * event stays, and it re-prices NOTHING (attribution only).
     *
     * Validation is deliberately minimal (the projector guards are the authority, and the repository
     * cannot see the read model, per the existing read/write split): a non-null [newSessionId] must be
     * non-blank (a blank id would fold to a dangling attribution).
     */
    suspend fun assignDeliverySession(
        targetEventSequenceId: Long,
        newSessionId: String?,
        note: String? = null,
    ) {
        require(newSessionId == null || newSessionId.isNotBlank()) { "newSessionId must be non-blank when assigning" }
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.DELIVERY_SESSION_ASSIGN,
                occurredAt = System.currentTimeMillis(),
                sessionId = newSessionId,
                payload = DeliverySessionAssignPayload(
                    targetEventSequenceId = targetEventSequenceId,
                    newSessionId = newSessionId,
                    note = note,
                ),
            ),
        )
        // P7: no note text — counts/ids only.
        Timber.tag(TAG).i(
            "DELIVERY_SESSION_ASSIGN appended for delivery seq %d (assigned=%b)",
            targetEventSequenceId, newSessionId != null,
        )
    }

    /**
     * Append a driver attestation that an accepted offer was invisibly unassigned (#810 B2 Tier 2), or
     * an UNDO. [targetOfferEventSequenceId] is the PK of the target `offer_record` (its source
     * `OFFER_ACCEPTED` sequenceId). [attested] `true` stamps `outcomeResolved = UNASSIGNED_ATTESTED`
     * (the accepted orphan leaves the counted-accept population); `false` clears it back to a normal
     * counted accept (the undo). The projector applies the stamp — with its fail-closed guards (row
     * exists, is an accepted offer, known value) — on its next drain; the original `OFFER_ACCEPTED`
     * event and its `outcome` column stay, and it re-prices NOTHING.
     *
     * The event carries NO `sessionId` (it targets an offer row by PK; attribution/liveness is not
     * touched, mirroring the corrections convention that a re-price/attest is bookkeeping, not activity).
     */
    suspend fun correctOfferOutcome(
        targetOfferEventSequenceId: Long,
        attested: Boolean,
        note: String? = null,
    ) {
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.OFFER_OUTCOME_CORRECTION,
                occurredAt = System.currentTimeMillis(),
                sessionId = null,
                payload = OfferOutcomeCorrectionPayload(
                    targetOfferEventSequenceId = targetOfferEventSequenceId,
                    resolvedOutcome = if (attested) OfferOutcomeResolution.UNASSIGNED_ATTESTED else null,
                    note = note,
                ),
            ),
        )
        // P7: no note text — counts/ids only.
        Timber.tag(TAG).i(
            "OFFER_OUTCOME_CORRECTION appended for offer seq %d (attested=%b)",
            targetOfferEventSequenceId, attested,
        )
    }

    /** #1134 — append a correction. SET requires a finite 0..MAX_REPORTED; CLEAR / RESTORE_MACHINE reject a value. */
    suspend fun correctSessionReport(sessionId: String, operation: String, value: Double? = null, note: String? = null) {
        require(operation in setOf(SessionReportOperation.SET, SessionReportOperation.CLEAR, SessionReportOperation.RESTORE_MACHINE)) {
            "unknown session report operation"
        }
        require(if (operation == SessionReportOperation.SET) SessionReportRule.isValidSet(value) else value == null) { "invalid session report value" }
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.SESSION_REPORT_CORRECTION,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = SessionReportCorrectionPayload(sessionId, operation, value, note),
            ),
        )
        Timber.tag(TAG).i("SESSION_REPORT_CORRECTION appended for session %s (op=%s)", sessionId, operation)
    }

    /** #1535: state a shift's miles. [miles] must pass [SessionMilesRule.isValidSet] (finite, 0..MAX_MILES). */
    suspend fun setShiftMiles(sessionId: String, miles: Double, note: String? = null) {
        require(SessionMilesRule.isValidSet(miles)) { "invalid shift miles" }
        appendMilesCorrection(sessionId, SessionMilesOperation.SET, miles, note)
    }

    /** #1535: drop the driver's miles so the shift reads its tracked odometer span again. */
    suspend fun restoreShiftMiles(sessionId: String) {
        appendMilesCorrection(sessionId, SessionMilesOperation.RESTORE_MACHINE, null, null)
    }

    private suspend fun appendMilesCorrection(sessionId: String, operation: String, miles: Double?, note: String?) {
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.SESSION_MILES_CORRECTION,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = SessionMilesCorrectionPayload(sessionId, operation, miles, note),
            ),
        )
        Timber.tag(TAG).i("SESSION_MILES_CORRECTION appended for session %s (op=%s)", sessionId, operation)
    }

    /**
     * #1599: append the dasher's receipt match, exactly [plan] as the sheet showed it. [commandId] is the sheet's;
     * [suggested] is the set the sheet pre-ticked when it opened (#1601), recorded sorted.
     */
    suspend fun matchReceipt(sessionId: String, commandId: String, plan: ReceiptMatchPlan, suggested: Set<Long>) {
        require(commandId.isNotBlank()) { "command id must not be blank" }
        require(plan.covered.isNotEmpty()) { "a match covers at least one delivery" }
        require(plan.receiptCents > 0) { "receipt must be positive" }
        require(plan.covered.all { (it.newPayCents ?: -1) >= 0 }) { "every covered share must be a non-negative amount" }
        require(plan.covered.sumOf { it.newPayCents ?: 0 } == plan.receiptCents) { "covered shares must sum to the receipt" }
        require(plan.cleared.all { it.newPayCents == null }) { "a cleared delivery carries no new pay" }
        val ids = (plan.covered + plan.cleared).map { it.deliveryEventSequenceId }
        require(ids.distinct().size == ids.size) { "a delivery appears once" }
        val lines = plan.covered.map { ReceiptMatchLine(it.deliveryEventSequenceId, ReceiptMatchRole.COVERED, it.priorPayCents, it.priorPayBasis, it.newPayCents) } +
            plan.cleared.map { ReceiptMatchLine(it.deliveryEventSequenceId, ReceiptMatchRole.CLEARED, it.priorPayCents, it.priorPayBasis, null) }
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.RECEIPT_MATCHED,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = ReceiptMatchedPayload(commandId, sessionId, plan.evidenceId, plan.receiptCents, lines, suggested.sorted()),
            ),
        )
        // P7: ids and counts only.
        Timber.tag(TAG).d(
            "RECEIPT_MATCHED command %s: %d covered, unchanged=%b",
            commandId, plan.covered.size, plan.covered.map { it.deliveryEventSequenceId }.toSet() == suggested,
        )
        Timber.tag(TAG).i(
            "RECEIPT_MATCHED appended for %s: %d covered, %d cleared", plan.evidenceId, plan.covered.size, plan.cleared.size,
        )
    }

    /** #1599: take back the match [matchCommandId]; the projector restores its rows or skips. */
    suspend fun undoReceiptMatch(sessionId: String, matchCommandId: String) {
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.RECEIPT_MATCH_UNDONE,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = ReceiptMatchUndonePayload(sessionId, matchCommandId),
            ),
        )
        Timber.tag(TAG).i("RECEIPT_MATCH_UNDONE appended for match %s", matchCommandId)
    }

    /**
     * #1606: append the dasher's answer to "Which offer was this delivery from?", exactly [plan] as the sheet showed
     * it. The projector links the offer to the job and writes the estimates it derives itself, or skips.
     */
    suspend fun answerOfferTie(sessionId: String, plan: OfferTiePlan) {
        require(plan.jobId.isNotBlank()) { "job id must not be blank" }
        require(plan.offerEventSequenceId > 0) { "offer sequence id must be positive" }
        require(plan.estimated.all { (it.newPayCents ?: -1) >= 0 }) { "every estimate must be a non-negative amount" }
        val ids = plan.estimated.map { it.deliveryEventSequenceId }
        require(ids.distinct().size == ids.size) { "a delivery appears once" }
        val lines = plan.estimated.map { OfferTieLine(it.deliveryEventSequenceId, it.priorPayCents, it.priorPayBasis, it.newPayCents!!) }
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.OFFER_TIE_ANSWERED,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = OfferTieAnsweredPayload(sessionId, plan.jobId, plan.offerEventSequenceId, lines),
            ),
        )
        // P7: ids and counts only.
        Timber.tag(TAG).i("OFFER_TIE_ANSWERED appended: offer seq %d, %d estimated", plan.offerEventSequenceId, lines.size)
    }

    /** #1606: take back the answer that linked offer [offerEventSequenceId] to job [jobId]; the projector restores it or skips. */
    suspend fun undoOfferTie(sessionId: String, jobId: String, offerEventSequenceId: Long) {
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.OFFER_TIE_ANSWER_UNDONE,
                occurredAt = System.currentTimeMillis(),
                sessionId = sessionId,
                payload = OfferTieAnswerUndonePayload(sessionId, jobId, offerEventSequenceId),
            ),
        )
        Timber.tag(TAG).i("OFFER_TIE_ANSWER_UNDONE appended: offer seq %d", offerEventSequenceId)
    }

    private companion object {
        private const val TAG = "Corrections"
    }
}
