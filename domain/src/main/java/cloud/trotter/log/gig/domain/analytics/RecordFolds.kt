package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.evaluation.evaluatedMiles
import cloud.trotter.log.gig.domain.evaluation.scoredFor
import cloud.trotter.log.gig.domain.evaluation.withVerdictFor
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.TaskUnassignedPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobAcceptMismatchPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.model.order.OrderChipShape
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.state.Platform

/** Provenance of a delivery's realized pay (#314) — mirrors the DB column, owned here as SSOT. */
object PayBasis {
    /** The drop's apportioned share of a combined receipt (`DropPayApportioner`, #528). */
    const val DROP_SHARE = "DROP_SHARE"
    /** The whole receipt total, stamped on this drop (single-drop / collapsed-receipt shape). */
    const val RECEIPT_TOTAL = "RECEIPT_TOTAL"
    /**
     * A full-receipt stamp on an IDENTITY-LESS drop of an ALREADY-delivered (multi-delivery)
     * job — dropped as suspect (#653). An identity-less phantom drop (customer AND address hash
     * both null — the #498 class, by construction: the payload copies the task's null hashes) in
     * a receipted stack arrives with the whole `parsedPay` and NO apportioned `dropRealizedPay`
     * share, while its sibling drops' shares already sum to that receipt; stamping the full
     * receipt here would double-count the period SUM. Fold-side defense-in-depth behind the
     * #498/#653 upstream identity firewall — no realizedPay/tip/base is recorded for such a row.
     * The identity check is load-bearing: an identity-BEARING full-receipt row on a multi-drop
     * job is the LEGITIMATE pre-#528 historical mint shape (N−1 null-pay rows + one announced
     * drop carrying the whole receipt — the job's only money) and must keep [RECEIPT_TOTAL].
     * A SUSPECT row is kept for auditability (this provenance names why its money is null) and
     * still counts as a delivery / advances the partition anchors — only its money is nulled.
     */
    const val SUSPECT_FULL_RECEIPT = "SUSPECT_FULL_RECEIPT"
    /**
     * An ESTIMATE basis (#691): the accepted offer's guaranteed total, split EQUALLY across the
     * job's owed dropoffs, stamped at completion when the WHOLE job was receipt-less (a DoorDash
     * shop order shows no per-delivery receipt — pay lives only on the offer + the running dash
     * total). The platform's actual per-drop split is unknowable without a receipt, so the honest
     * estimate is the offer total ÷ drops. Consumed only when no sibling drop of the same job folded
     * with receipt-derived pay (the mixed-receipt guard); tip/base stay null (no itemization).
     * Surfaced as "est. offer pay" in the UI and as `OFFER_PAY` in the CSV `pay_basis` column so the
     * estimate is never silent (the #689 precedent).
     */
    const val OFFER_PAY = "OFFER_PAY"

    /** No pay signal on the completion (receipt-skipped #596). */
    const val NONE = "NONE"

    /**
     * A driver-entered missed delivery (#650); pay/tip/miles are the driver's own statement, not a
     * capture. Keeps a manual correction distinguishable from a machine-captured row forever.
     */
    const val MANUAL = "MANUAL"

    /**
     * A machine-captured row whose pay was re-priced by a driver PAY_ADJUSTMENT (#650); the original
     * event remains in the log — the re-price is a later event, never a destructive edit.
     */
    const val USER_CORRECTED = "USER_CORRECTED"

    /**
     * The dasher matched a saved receipt to this delivery (#1599): its share of an even split of the receipt. Driver-owned
     * (the match stamps `driverAdjustedAt`), so a machine re-price never overwrites it. Not in [RECEIPT_EVIDENCE]: that
     * list is the #691 guard's machine receipts, read through `originalPayBasis`, which a match never rewrites.
     */
    const val RECEIPT_MATCHED = "RECEIPT_MATCHED"

    /**
     * The bases that PROVE a receipt existed for a job (#691 mixed-receipt guard). [DROP_SHARE] /
     * [RECEIPT_TOTAL] carry receipt dollars directly; [SUSPECT_FULL_RECEIPT] is a receipt whose
     * money was nulled as a double-count guard (#653) — the receipt still HAPPENED, so it must deny
     * the offer-pay estimate to a receipt-less sibling of the same job. This is the ONE definition
     * both sides of the guard derive from: the in-fold `receiptedJobIds` accumulation here and the
     * `AnalyticsDao.receiptedJobIdsInSession` hydration IN-list (built from the same const vals).
     * Deliberately EXCLUDES [USER_CORRECTED] (formerly a hydration wrinkle, #691 VET F1; CLOSED by
     * the v11 receipt-evidence persistence, #703 — the DAO now hydrates on `COALESCE(originalPayBasis,
     * payBasis)`, so a re-priced row keeps its FIRST-fold basis as receipt evidence) and the
     * estimate/none bases.
     */
    val RECEIPT_EVIDENCE: List<String> = listOf(DROP_SHARE, RECEIPT_TOTAL, SUSPECT_FULL_RECEIPT)
}

/**
 * Provenance of a delivery's frozen operating-cost-per-mile (#314) — an IMMUTABLE fact, never
 * re-costed when the economy editor changes. Owned here as the SSOT the fold and the DB share.
 */
object CostBasis {
    /**
     * From a closing offer's frozen `OfferEvaluation.operatingCostPerMile` in the same session.
     * Correlated at **session** granularity (not a per-job offer↔delivery join, which the event log
     * cannot express): operating-cost-per-mile derives from the one `UserEconomy` a session runs
     * under, so every offer in the session shares it and it is the correct basis for any delivery.
     */
    const val OFFER_FROZEN = "OFFER_FROZEN"

    /** Stamped self-contained into the completion event (reserved; no live source stamps it yet). */
    const val CAPTURED = "CAPTURED"

    /**
     * No offer basis available (a delivery in an offer-less/healed session, or one whose offer
     * predates the fold watermark) — the current economy's cpm was used. Honestly flagged; NOT
     * rebuild-stable (a later refold re-stamps it with that day's economy).
     */
    const val CURRENT_FALLBACK = "CURRENT_FALLBACK"

    /** Neither an offer basis nor a current economy — no net computable. */
    const val NONE = "NONE"
}

/**
 * A delivery read-model row as produced by the pure fold — the `:domain` shape the projector maps
 * 1:1 onto `DeliveryRecordEntity` at the transaction edge (`:domain` cannot see `:core:database`).
 */
data class DeliveryFold(
    val eventSequenceId: Long,
    val sessionId: String?,
    val platform: String,
    val jobId: String,
    val taskId: String,
    val storeName: String?,
    val customerHash: String?,
    val addressHash: String?,
    val phaseStartedAt: Long,
    val arrivedAt: Long?,
    val completedAt: Long,
    val deadlineMillis: Long?,
    val realizedPay: Double?,
    val payBasis: String,
    val tip: Double?,
    /** Driver-entered cash tip (#688) — set only on a MANUAL fold; null on a machine completion. */
    val cashTip: Double?,
    val basePay: Double?,
    val odometerAtCompletion: Double?,
    val realizedMiles: Double?,
    val realizedMinutes: Double?,
    val frozenCostPerMile: Double?,
    /** Fuel component of [frozenCostPerMile] (per-mile), frozen from the offer basis; null off it (#659). */
    val frozenFuelPerMile: Double?,
    /** Non-fuel component of [frozenCostPerMile] (per-mile), frozen from the offer basis; null off it (#659). */
    val frozenNonFuelPerMile: Double?,
    val netProfit: Double?,
    val costBasis: String,
    /**
     * The FULL receipt store-form set (#159 B1/B2) — every `parsedPay.customerTips[].type` on the ONE
     * completion that carried `parsedPay`; null on receipt-less drops. Persisted to
     * `delivery_records.payoutStoreForms` (serialized), so store resolution reads the running keys from
     * ROWS (never a trigger event), keeping every store of a multi-store stack keyed and monotonic.
     */
    val payoutStoreForms: List<String>? = null,
    /**
     * Claimed measured store leg (normalized store match, else FIFO, once per leg). Legacy drops
     * stamp null and retain the existing closed-store-leg retirement policy. Provenance survives
     * budget capping and driver edits; a leg-sum mismatch alone does not identify a driver edit.
     */
    val milesToStore: Double? = null,
    /** Measured arrival leg for this task; allocation is capped by its job budget (#1108). */
    val milesToDropoff: Double? = null,
    val milesBasis: MilesBasis = MilesBasis.UNKNOWN,
    val jobOfferCount: Int? = null,
    val soleOfferHash: String? = null,
    /**
     * The arrival odometer from the `DELIVERY_ARRIVED` event that STAMPED `Task.arrivedAt`
     * (`occurredAt == payload.arrivedAt`, #1310), present or absent. With
     * `pickup_records.odometerAtConfirmation` it is the #254 sampler's measured transit distance;
     * a re-arrival or re-sight never fills a missing reading.
     */
    val odometerAtArrival: Double? = null,
    /** The job's distinct, blank-free offer hashes (`DeliveryPayload.jobOfferHashes`); null when none (#1516). */
    val jobOfferHashes: List<String>? = null,
)

/**
 * A completed-pickup read-model row as produced by the pure fold (#159) — mapped 1:1 onto
 * `PickupRecordEntity`. Folded from `PICKUP_CONFIRMED` (the closing event of the pickup phase);
 * `storeKey` is stamped later by store resolution, so it is not on this fold shape.
 */
data class PickupFold(
    val eventSequenceId: Long,
    val sessionId: String?,
    val platform: String,
    val jobId: String,
    val taskId: String,
    val storeName: String,
    val phaseStartedAt: Long,
    val arrivedAt: Long?,
    val confirmedAt: Long?,
    val deadlineMillis: Long?,
    val activity: String?,
    /** Enriched store address (#159 D4) — the only row source for `stores.address`. */
    val storeAddress: String?,
    val odometerAtConfirmation: Double? = null,
    /** The job's distinct, blank-free offer hashes (`PickupPayload.jobOfferHashes`); null when none (#1516). */
    val jobOfferHashes: List<String>? = null,
)

/**
 * A store-resolution trigger (#159) the pure fold emits for the orchestrator to run INSIDE the batch
 * transaction against the job's committed rows (resolve-from-rows — there is NO per-job accumulator,
 * F1). Emitted on every `DELIVERY_COMPLETED` (job-scoped) and `DASH_STOP` (session-scoped: [jobId]
 * null ⇒ enumerate the session's jobs, L2); the projector also emits one for each inferred-closed
 * session. Re-runnable and convergent: because resolution reads committed rows (never a single-event
 * payout), a later trigger recomputes the SAME keys (B1).
 */
data class StoreResolution(
    val sessionId: String?,
    val platform: String,
    /** null ⇒ session-level: enumerate the session's jobs and resolve each. */
    val jobId: String?,
    /** The job's offer hashes for the exact offer↔job link; empty ⇒ temporal fallback (F4/F12). */
    val offerHashes: List<String>,
)

/** An offer read-model row as produced by the pure fold — mapped 1:1 onto `OfferRecordEntity`. */
data class OfferFold(
    val eventSequenceId: Long,
    val sessionId: String?,
    val platform: String,
    val offerHash: String,
    val outcome: String,
    val presentedAt: Long,
    val decidedAt: Long,
    val payAmount: Double?,
    val distanceMiles: Double?,
    val itemCount: Int,
    val merchantName: String?,
    val score: Double?,
    val action: String?,
    val quality: String?,
    val estNetPay: Double?,
    val estDollarsPerHour: Double?,
    val estDollarsPerMile: Double?,
    val estTimeMinutes: Double?,
    val estOperatingCostPerMile: Double?,
    /** `fuelCostEstimate ÷ distanceMiles` (per-mile); null when distance ≤ 0. Rebuild-stable split hydration (#659). */
    val estFuelPerMile: Double?,
    /** `nonFuelCostEstimate ÷ distanceMiles` (per-mile); null when distance ≤ 0 (#659). */
    val estNonFuelPerMile: Double?,
    val orderCount: Int? = null,
    /** Every parsed entry proves one order (a store name or a type chip explicitly counting 1). */
    val orderCountProven: Boolean? = null,
    val isShop: Boolean? = null,
    /** `ParsedOffer.effectiveScope.name`, so a payload from before the scope field still records its scope (#1516). */
    val offerScope: String? = null,
    /** `ParsedOffer.quoteBasis.name` (#1516). */
    val quoteBasis: String? = null,
    /** #1119 S2: the jobs this offer tied on at its store (`OfferPayload.ambiguousJobIds`); empty for every other row. */
    val ambiguousJobIds: List<String> = emptyList(),
)

/**
 * The result of folding ONE event: the updated session [context] (null when the event carries no
 * sessionId and so touches no session), any [delivery]/[offer] record it produced, and — for a
 * DASH_START whose session was not previously known — [freshSession] so the orchestrator can run
 * the inferred-close of prior open sessions. [skip] names why an event produced nothing (a null/
 * malformed payload), so the projector can count + WARN per batch.
 */
data class FoldOutcome(
    val context: SessionFoldContext? = null,
    val delivery: DeliveryFold? = null,
    val offer: OfferFold? = null,
    val freshSession: Boolean = false,
    val skip: String? = null,
    /**
     * A driver PAY_ADJUSTMENT decision (#650): the pure fold decides WHICH row to re-price and to
     * what, but cannot read the target `delivery_record` (it is not the session accumulator) — the
     * orchestrator applies it inside the batch transaction after the delivery/offer upserts.
     */
    val payAdjustment: PayAdjustmentFold? = null,
    /**
     * A driver DELIVERY_ADJUSTMENT decision (#688): the widened multi-field re-apply. Same shape as
     * [payAdjustment] — the pure fold decides WHICH row and WHICH fields change; the orchestrator
     * applies it by-PK inside the batch transaction after the upserts.
     */
    val deliveryAdjustment: DeliveryAdjustmentFold? = null,
    val expenseLogged: ExpenseLoggedFold? = null,
    val fuelFillup: FuelFillupFold? = null,
    val ledgerVoid: LedgerVoidFold? = null,
    /** A completed-pickup visit row (#159), from `PICKUP_CONFIRMED`. */
    val pickup: PickupFold? = null,
    /** A store-resolution trigger (#159) the orchestrator runs against the job's committed rows. */
    val resolution: StoreResolution? = null,
    /**
     * A machine `DELIVERY_RECEIPT_REPRICE` decision (#1033 layer 2): the receipt was expanded after the
     * completion was already minted off the collapsed shape, so this drop is re-priced from the
     * itemization. Same shape as the driver corrections — the pure fold decides WHICH row and WHICH
     * values; the orchestrator applies it by (jobId, taskId) inside the batch transaction.
     */
    val receiptReprice: ReceiptRepriceFold? = null,
    /** A receipt evidence record (#1598), from `RECEIPT_OBSERVED`; the orchestrator upserts it by evidence id. */
    val receipt: ReceiptFold? = null,
    /**
     * A driver DELIVERY_SESSION_ASSIGN decision (#660 piece 2): the pure fold decides WHICH row and
     * WHICH session (null ⇒ unassign), but cannot read/guard the target `delivery_record` here — the
     * orchestrator applies the re-attribution (with its fail-closed guards) inside the batch transaction.
     */
    val sessionAssign: SessionAssignFold? = null,
    val sessionReportCorrection: SessionReportCorrectionFold? = null,
    val sessionMilesCorrection: SessionMilesCorrectionFold? = null,
    /**
     * A JOB_ACCEPT_MISMATCH Tier-1 orphan-reconcile trigger (#810 B2): the pure fold cannot read the
     * job's committed offer/delivery rows here, so the orchestrator runs the store-evidence join
     * ([JobAcceptMismatchResolver]) against them inside the batch transaction and stamps
     * `outcomeResolved = UNASSIGNED_INFERRED` on a single cross-store orphan (else leaves it for Tier 2).
     */
    val offerReconcile: OfferReconcileFold? = null,
    /**
     * A driver OFFER_OUTCOME_CORRECTION decision (#810 B2 Tier 2): the pure fold decides WHICH offer
     * row and WHICH resolution (null ⇒ undo), but cannot read/guard the target `offer_record` here —
     * the orchestrator applies the stamp inside the batch transaction.
     */
    val offerOutcomeCorrection: OfferOutcomeCorrectionFold? = null,
    /** A recorded unassign's stamp on its job's accepted offers ([OfferRepairFolds.unassign]). */
    val offerUnassign: OfferUnassignFold? = null,
    /** A missed delivery added from an accepted offer: the source link the projector validates and stores. */
    val manualSourceLink: ManualSourceLinkFold? = null,
    /** A hand-added delivery's removal ([OfferRepairFolds.removeManual]). */
    val manualDeliveryRemove: ManualDeliveryRemoveFold? = null,
    /** The dasher's receipt match (#1599, [ReceiptMatchFolds.foldMatched]); the projector applies it all or nothing. */
    val receiptMatch: ReceiptMatchFold? = null,
    /** The dasher's undo of a receipt match (#1599, [ReceiptMatchFolds.foldUndone]). */
    val receiptMatchUndo: ReceiptMatchUndoFold? = null,
    /** A machine whole-job settlement revision (#1601, [ReceiptMatchFolds.foldJobSettled]); applied all or nothing. */
    val jobSettlement: JobSettlementFold? = null,
    /** The dasher's tie answer and its undo (#1606, [OfferTieFolds]); the projector applies each all or nothing. */
    val offerTieAnswer: OfferTieAnswerFold? = null,
    val offerTieUndo: OfferTieUndoFold? = null,
)

/**
 * A driver's re-price decision (#650) — the pure fold's output for a PAY_ADJUSTMENT. The orchestrator
 * looks up [targetEventSequenceId] in `delivery_records` and rewrites its realizedPay to [newPay]
 * (payBasis → `USER_CORRECTED`, net recomputed against the row's OWN frozen cost basis). Because a
 * PAY_ADJUSTMENT always sequences after its target's DELIVERY_COMPLETED, a from-zero refold replays
 * them in order and reproduces identical rows.
 */
data class PayAdjustmentFold(
    val targetEventSequenceId: Long,
    val newPay: Double,
)

/**
 * A driver's widened re-apply decision (#688) — the pure fold's output for a DELIVERY_ADJUSTMENT.
 * Every field is optional (null ⇒ that column of the target row is left unchanged); the orchestrator
 * looks up [targetEventSequenceId] and copies each non-null field into the row, applying the basis /
 * net rules (payBasis flips to `USER_CORRECTED` iff [newPay] is non-null on a machine row; MANUAL
 * stays MANUAL; a cash/tip/store-only edit touches neither basis nor net). Because a DELIVERY_ADJUSTMENT
 * always sequences after its target, a from-zero refold replays them in order and reproduces identical
 * rows. `note` is intentionally absent — it lives only in the event payload and changes no column.
 */
data class DeliveryAdjustmentFold(
    val targetEventSequenceId: Long,
    val newStoreName: String? = null,
    val newPay: Double? = null,
    val newTip: Double? = null,
    val newCashTip: Double? = null,
    val newMiles: Double? = null,
)

/**
 * A machine receipt re-price decision (#1033 layer 2) — the pure fold's output for a
 * `DELIVERY_RECEIPT_REPRICE`. The orchestrator looks up the row by ([jobId], [taskId]) — the state
 * machine never sees sequence ids, which is the one structural difference from the driver-correction
 * folds — and copies [realizedPay]/[tip]/[basePay] into it, flipping `payBasis` to
 * [PayBasis.DROP_SHARE], recomputing net against the row's OWN frozen cpm, preserving
 * `originalPayBasis`, and stamping `receiptRepricedAt`.
 *
 * [tip]/[basePay] follow the SAME sole-drop rule the completion fold uses ([soleDropOfReceipt]) — the
 * itemization is only attributable to a drop that carries the WHOLE receipt; a stacked drop gets its
 * apportioned share as pay and null itemization, exactly as `DeliveryFolds.foldDeliveryCompleted`
 * would have stamped it had the expanded receipt arrived in time.
 *
 * Because the re-price always sequences AFTER its target's completion, a from-zero refold replays
 * them in order and reproduces identical rows.
 */
data class ReceiptRepriceFold(
    val jobId: String,
    val taskId: String,
    /** This drop's apportioned share of the expanded receipt. */
    val realizedPay: Double,
    /** `parsedPay.totalTip` when this drop IS the receipt's sole drop, else null. */
    val tip: Double? = null,
    /** `parsedPay.totalBasePay` under the same sole-drop rule. */
    val basePay: Double? = null,
    /** The event's own `occurredAt` — stamped into `delivery_records.receiptRepricedAt`. */
    val repricedAt: Long,
)

/** #1134 driver report decision; applied by session PK inside the projector transaction. */
data class SessionReportCorrectionFold(val sessionId: String, val operation: String, val value: Double?)

/** #1535 driver miles decision, already validated by the fold; applied by session PK inside the projector transaction. */
data class SessionMilesCorrectionFold(val sessionId: String, val operation: String, val miles: Double?)

/**
 * A driver's session-(re)attribution decision (#660 piece 2) — the pure fold's output for a
 * DELIVERY_SESSION_ASSIGN. The orchestrator looks up [targetEventSequenceId] in `delivery_records` and,
 * subject to its fail-closed guards (movable-rows-only, real ENDED target session, platform coherence,
 * cash-bearing-unassign block), rewrites ONLY the row's `sessionId` (→ [newSessionId]; null ⇒ unassign
 * back to the "(No session)" bucket) and its `sessionAssigned` marker — never any frozen economy column.
 * Because a DELIVERY_SESSION_ASSIGN always sequences after its target's completion AND after the target
 * session's `DASH_STOP`, a from-zero refold replays them in order and reproduces identical rows/counters.
 * `note` is intentionally absent — it lives only in the event payload and changes no column.
 */
data class SessionAssignFold(
    val targetEventSequenceId: Long,
    val newSessionId: String? = null,
)

/**
 * A Tier-1 orphan-reconcile decision (#810 B2) — the pure fold's output for a `JOB_ACCEPT_MISMATCH`.
 * The orchestrator loads the closing [jobId]'s accepted `offer_records` (by [acceptedOfferHashes] +
 * [sessionId]) and its delivered `delivery_records`, runs [JobAcceptMismatchResolver.resolveOrphan]
 * over their store evidence, and — only when a single cross-store orphan is proven — stamps that offer
 * row's `outcomeResolved = UNASSIGNED_INFERRED`. Every ambiguous shape falls through untouched to Tier
 * 2. Because the mismatch event always sequences AFTER the job's offers/deliveries, a from-zero refold
 * replays it against the same committed rows and reproduces the identical stamp (or non-stamp).
 * A `sessionId`-less mismatch cannot scope its session-keyed offer lookup, so the orchestrator no-ops.
 */
data class OfferReconcileFold(
    val jobId: String,
    val sessionId: String?,
    val acceptedOfferHashes: List<String>,
)

/**
 * A driver's offer-outcome attestation (#810 B2 Tier 2) — the pure fold's output for an
 * `OFFER_OUTCOME_CORRECTION`. The orchestrator looks up [targetOfferEventSequenceId] in `offer_records`
 * and, subject to its fail-closed guards (row exists, is an ACCEPTED offer, known resolution value),
 * stamps ONLY `outcomeResolved` to [resolvedOutcome] (null ⇒ undo back to a normal counted accept) —
 * never any frozen estimate column. Because the correction always sequences after its target's
 * `OFFER_ACCEPTED`, a from-zero refold replays it in order and reproduces the identical stamp.
 */
data class OfferOutcomeCorrectionFold(
    val targetOfferEventSequenceId: Long,
    val resolvedOutcome: String? = null,
)

/**
 * The pure event-sourced fold (#314): `(event, session context, current cpm) → record deltas`.
 *
 * No Android, no DB, no wall clock — driven only by the event's own timestamps and metadata, so a
 * backfill from watermark 0 and an incremental catch-up fold produce the same rows, and a
 * `projectorVersion` rebuild reproduces them. The orchestrator owns everything impure: paging,
 * context hydration from the record tables, the inferred-close DB query, and the records+watermark
 * transaction — and that transaction is what makes the fold **exactly-once**: delivery/offer rows
 * are keyed by source `sequenceId` (REPLACE-idempotent), but the folded session *counters* are not,
 * so re-processing an already-folded event WOULD double them — which the atomic watermark prevents
 * (a re-run over a drained log folds nothing; only new events past the watermark are ever folded).
 *
 * [currentCostPerMile] is the live economy's operating cost-per-mile, supplied by the orchestrator
 * only for the [CostBasis.CURRENT_FALLBACK] path (a delivery with no offer basis); it never
 * overrides an [CostBasis.OFFER_FROZEN] basis, so an economy edit cannot move a frozen row that has
 * one.
 */
object RecordFolds {

    /**
     * A correction describes a past row; its write-time odometer (if any) never measures
     * the session or a job budget. Field corrections carry no odometer stamp today;
     * their handlers retain their own liveness advances.
     */
    internal val BOOKKEEPING_EVENTS = setOf(
        AppEventType.DELIVERY_RECEIPT_REPRICE,
        // #1598: receipt evidence moves no money and measures nothing.
        AppEventType.RECEIPT_OBSERVED,
        AppEventType.PAY_ADJUSTMENT,
        AppEventType.DELIVERY_ADJUSTMENT,
        AppEventType.EXPENSE_LOGGED,
        AppEventType.ODOMETER_READING,
        AppEventType.DASH_VEHICLE,
        AppEventType.FUEL_FILLUP,
        AppEventType.LEDGER_ENTRY_VOIDED,
        AppEventType.MANUAL_DELIVERY,
        AppEventType.MANUAL_DELIVERY_REMOVED,
        AppEventType.DELIVERY_SESSION_ASSIGN,
        AppEventType.OFFER_OUTCOME_CORRECTION,
        AppEventType.RECEIPT_MATCHED,
        AppEventType.RECEIPT_MATCH_UNDONE,
        // #1601: a machine settlement moves money onto existing rows; it measures nothing.
        AppEventType.JOB_RECEIPT_SETTLED,
        AppEventType.OFFER_TIE_ANSWERED,
        AppEventType.OFFER_TIE_ANSWER_UNDONE,
        AppEventType.SESSION_REPORT_CORRECTION,
        AppEventType.SESSION_MILES_CORRECTION,
    )

    fun foldEvent(
        event: SequencedAppEvent,
        context: SessionFoldContext?,
        currentCostPerMile: Double?,
    ): FoldOutcome {
        val e = event.event
        if (e.type in BOOKKEEPING_EVENTS) {
            return foldMeasuredEvent(event, context, currentCostPerMile)
        }
        val sid = e.sessionId
        val odo = event.metadata?.odometer
        val jobId = when (val payload = e.payload) {
            is PickupPayload -> payload.jobId
            is DeliveryPayload -> payload.jobId
            is TaskUnassignedPayload -> payload.jobId
            is JobAcceptMismatchPayload -> payload.jobId
            else -> null
        }
        val jobContext = if (sid != null && jobId != null) {
            resolveContext(context, sid, e.occurredAt).measureJob(jobId, odo)
        } else context
        val measuredContext = jobContext?.takeIf {
            it.sessionId == (sid ?: when (val payload = e.payload) {
                is SessionStartPayload -> payload.sessionId
                is SessionStopPayload -> payload.sessionId
                else -> null
            })
        }?.measureSession(odo) ?: jobContext
        return foldMeasuredEvent(event, measuredContext, currentCostPerMile)
    }

    private fun foldMeasuredEvent(
        event: SequencedAppEvent,
        context: SessionFoldContext?,
        currentCostPerMile: Double?,
    ): FoldOutcome {
        val e = event.event
        val sid = e.sessionId
        val odo = event.metadata?.odometer
        return when (e.type) {
            AppEventType.DASH_START -> foldDashStart(event, context)
            AppEventType.OFFER_ACCEPTED,
            AppEventType.OFFER_DECLINED,
            AppEventType.OFFER_TIMEOUT,
            AppEventType.OFFER_NOT_TAKEN -> foldOffer(event, context)
            AppEventType.DELIVERY_COMPLETED -> DeliveryFolds.foldDeliveryCompleted(event, context, currentCostPerMile)
            // #688 phase B leg-anchor events (each also keeps the pre-existing liveness advance) —
            // the leg machinery lives in LegFolds (P3 file split, #688 review Fix 6).
            AppEventType.PICKUP_ARRIVED -> LegFolds.foldPickupArrived(event, context)
            AppEventType.DELIVERY_ARRIVED -> LegFolds.foldDeliveryArrived(event, context)
            AppEventType.DELIVERY_CONFIRMED -> LegFolds.foldDeliveryConfirmed(event, context)
            // #736 unassign-via-help (#688 review Fix 2): a leg-state-only arm — purge the abandoned
            // task's pending legs so a surviving sibling can't inherit them, liveness advanced exactly
            // as the old catch-all `else` arm did (read-model row-inert; no record minted).
            // The recorded unassign also stamps its job's accepted offers (`offer_records.unassignedAt`).
            AppEventType.TASK_UNASSIGNED -> LegFolds.foldTaskUnassigned(event, context)
                .copy(offerUnassign = OfferRepairFolds.unassign(event))
            AppEventType.PICKUP_CONFIRMED -> DeliveryFolds.foldPickupConfirmed(event, context)
            AppEventType.MANUAL_DELIVERY -> CorrectionFolds.foldManualDelivery(event, context, currentCostPerMile)
            AppEventType.MANUAL_DELIVERY_REMOVED -> OfferRepairFolds.removeManual(event, context)
            AppEventType.PAY_ADJUSTMENT -> CorrectionFolds.foldPayAdjustment(event, context)
            AppEventType.EXPENSE_LOGGED -> CorrectionFolds.foldExpenseLogged(event, context)
            AppEventType.ODOMETER_READING -> FoldOutcome()
            AppEventType.DASH_VEHICLE -> FoldOutcome()
            AppEventType.FUEL_FILLUP -> CorrectionFolds.foldFuelFillup(event, context)
            AppEventType.LEDGER_ENTRY_VOIDED -> CorrectionFolds.foldLedgerVoid(event, context)
            AppEventType.DELIVERY_ADJUSTMENT -> CorrectionFolds.foldDeliveryAdjustment(event, context)
            AppEventType.DELIVERY_RECEIPT_REPRICE -> CorrectionFolds.foldDeliveryReceiptReprice(event, context)
            AppEventType.RECEIPT_OBSERVED -> ReceiptFolds.foldReceiptObserved(event, context)
            AppEventType.SESSION_REPORT_CORRECTION -> CorrectionFolds.foldSessionReportCorrection(event, context)
            AppEventType.SESSION_MILES_CORRECTION -> CorrectionFolds.foldSessionMilesCorrection(event, context)
            AppEventType.DELIVERY_SESSION_ASSIGN -> CorrectionFolds.foldDeliverySessionAssign(event, context)
            AppEventType.OFFER_OUTCOME_CORRECTION -> CorrectionFolds.foldOfferOutcomeCorrection(event, context)
            AppEventType.RECEIPT_MATCHED -> ReceiptMatchFolds.foldMatched(event, context)
            AppEventType.RECEIPT_MATCH_UNDONE -> ReceiptMatchFolds.foldUndone(event, context)
            AppEventType.JOB_RECEIPT_SETTLED -> ReceiptMatchFolds.foldJobSettled(event, context)
            AppEventType.OFFER_TIE_ANSWERED -> OfferTieFolds.foldAnswered(event, context)
            AppEventType.OFFER_TIE_ANSWER_UNDONE -> OfferTieFolds.foldUndone(event, context)
            // #810 B2 Tier 1: emit the orphan-reconcile trigger (the orchestrator runs the store-evidence
            // join against committed rows in-transaction) AND still advance liveness exactly as the old
            // read-model-inert `else` arm did (the #810 B1 tripwire mints no record itself).
            AppEventType.JOB_ACCEPT_MISMATCH -> foldJobAcceptMismatch(event, context)
            AppEventType.DASH_STOP -> foldDashStop(event, context)
            // Every other session-attributed event just advances the liveness/odometer anchors so
            // the open-session duration and lastOdometer stay honest; the watermark still moves past
            // them. Events with no session touch nothing.
            else -> {
                if (sid == null) return FoldOutcome(context = context)
                val ctx = resolveContext(context, sid, e.occurredAt)
                FoldOutcome(context = ctx.advance(e.occurredAt, odo))
            }
        }
    }

    private fun foldDashStart(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val p = e.payload as? SessionStartPayload
            ?: return FoldOutcome(context = context, skip = "DASH_START: missing/malformed payload")
        val sid = e.sessionId ?: p.sessionId
        val platform = Platform.fromName(p.platform) ?: Platform.Unknown
        val odo = event.metadata?.odometer?.takeIf { it.isFinite() }
        // A RECOVERY (or any duplicate) re-start of a session that was ALREADY STARTED WITH A REAL
        // PLATFORM must NOT clobber the original startedAt/platform/startOdometer — keep the earlier
        // anchor, only fill a still-null odometer and advance liveness. Not a fresh session ⇒ no
        // inferred-close. The `platform != Unknown` guard is load-bearing: a `_unknown` placeholder
        // (synthesized for a pre-DASH_START event, possibly PERSISTED and rehydrated across a batch
        // boundary and thus carrying started=true) must fall through to the upgrade arm below, or the
        // real platform/startedAt would be discarded and the session would stay `_unknown` forever.
        if (context != null && context.sessionId == sid && context.started && context.platform != Platform.Unknown) {
            return FoldOutcome(
                context = context.copy(
                    startOdometer = context.startOdometer ?: odo,
                    lastEventAt = maxOf(context.lastEventAt, e.occurredAt),
                    lastOdometer = odo ?: context.lastOdometer,
                    // Already a real start — keep its original startSource; only fill if somehow null.
                    startSource = context.startSource ?: p.source,
                    // #688: keep the running leg anchor; only fill it if the placeholder had none.
                    // No session re-base here (#1108 r3): the session was ALREADY started, so every
                    // mile measured since is in-dash mileage — a recovery re-start that first carries
                    // an odometer must not erase it.
                    legState = context.legState.copy(prevLegOdometer = context.legState.prevLegOdometer ?: odo),
                ),
            )
        }
        // A placeholder synthesized for a session-scoped event ordered just ahead of DASH_START (in
        // the same batch OR persisted and rehydrated in a later one) is UPGRADED here with the real
        // platform/startedAt/startOdometer; its accumulated counters and liveness carry over. This
        // still counts as a fresh session (its first true start).
        if (context != null && context.sessionId == sid) {
            return FoldOutcome(
                context = context.copy(
                    platform = platform,
                    startedAt = p.startedAt,
                    startOdometer = context.startOdometer ?: odo,
                    lastEventAt = maxOf(context.lastEventAt, e.occurredAt),
                    lastOdometer = odo ?: context.lastOdometer,
                    started = true,
                    startSource = p.source,
                    // #688: the placeholder's counters/liveness carry over; seed the leg anchor if unset.
                    legState = context.legState.copy(
                        prevLegOdometer = context.legState.prevLegOdometer ?: odo,
                        // #1108: the placeholder measured a PRE-start reading; re-base the session
                        // measurement at the start odometer (after measureSession ran), keeping only
                        // what a pre-start completion already allocated.
                        sessionMeasured = if (context.startOdometer == null && odo != null) {
                            context.legState.sessionAllocated
                        } else context.legState.sessionMeasured,
                    ),
                ),
                freshSession = true,
            )
        }
        return FoldOutcome(
            context = SessionFoldContext(
                sessionId = sid,
                platform = platform,
                startedAt = p.startedAt,
                lastEventAt = e.occurredAt,
                startOdometer = odo,
                lastOdometer = odo,
                started = true,
                startSource = p.source,
                // #688: initialize the leg anchor to the start odometer (null ⇒ first leg unknown).
                legState = LegState(prevLegOdometer = odo),
            ),
            freshSession = true,
        )
    }

    private fun foldOffer(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val p = e.payload as? OfferPayload
            ?: return FoldOutcome(context = context, skip = "${e.type}: missing/malformed payload")
        val sid = e.sessionId
        val ctx = sid?.let { resolveContext(context, it, e.occurredAt) }
        val platformWire = ctx?.platform?.wire ?: Platform.Unknown.wire
        val parsed = p.parsedOffer
        // #1733: read through the parsed pay, so a stored evaluation that scored an unread pay as $0 has no verdict.
        val eval = p.evaluation?.withVerdictFor(parsed)
        val chipCounts = parsed.orders.map { OrderChipShape.count(it.storeName) }
        val orderCountProven = parsed.orders.isNotEmpty() && parsed.orders.indices.all { i ->
            parsed.orders[i].storeName.isNotBlank() && (chipCounts[i] == null || chipCounts[i] == 1)
        }
        // Per-mile fuel/non-fuel split from the SAME frozen evaluation the cpm comes from: the eval
        // carries route-total estimates + distance, so per-mile = estimate ÷ distanceMiles. Guard a
        // non-positive distance → null split (the delivery falls back to the 3-step waterfall). By
        // construction fuelPerMile + nonFuelPerMile ≈ operatingCostPerMile (both totals are that same
        // per-mile rate × distance), the invariant the waterfall relies on (#659).
        val evalDist = eval?.distanceMiles
        val fuelPerMile = if (eval != null && eval.hasDistanceMetrics && evalDist != null) eval.fuelCostEstimate / evalDist else null
        val nonFuelPerMile = if (eval != null && eval.hasDistanceMetrics && evalDist != null) eval.nonFuelCostEstimate / evalDist else null
        // #936: an offer whose distance never parsed gets NO verdict — its evaluation carries 0.0
        // PLACEHOLDERS in every rate field and a placeholder score, because nothing was scored. The
        // frozen estimate columns are nullable precisely so the Decisions-tab aggregates
        // (`AVG(score)`, `AVG(estDollarsPerHour)`, `Σ estNetPay`) can yield null instead of a
        // fabricated 0 (see [OfferScoreOutcomeRow]) — so hand them null. The honest facts still
        // record: `action`/`quality` (NOTHING/UNKNOWN), the parsed pay + null distance, and the
        // economy's own `operatingCostPerMile`, which is not distance-derived.
        // #1733: an unread pay is the same: est* columns null and UNKNOWN quality, also for events recorded before.
        val scoredEval = eval?.takeIf { it.hasDistanceMetrics }
        val pricedEval = scoredEval?.scoredFor(parsed)
        val offer = OfferFold(
            eventSequenceId = event.sequenceId,
            sessionId = sid,
            platform = platformWire,
            offerHash = p.offerHash,
            outcome = e.type.name,
            presentedAt = p.presentedAt,
            decidedAt = p.decidedAt,
            payAmount = parsed.payAmount,
            // #1729: the evaluation's miles when it measured them (the drive to the store included on a delivery-leg
            // offer), so the stored $/mi and miles share one denominator. Equal to the parsed miles on every other offer.
            distanceMiles = parsed.evaluatedMiles(eval),
            itemCount = parsed.itemCount,
            // #882: the eval-less fallback routes through the same display-store SSOT the
            // evaluator uses, so an un-evaluated offer records the store the dasher saw rather
            // than the identity-bearing first order (the Uber stack card's type chip).
            merchantName = eval?.merchantName ?: parsed.displayStoreText.takeIf { it.isNotBlank() },
            score = pricedEval?.score,
            action = eval?.action?.name,
            quality = eval?.qualityLevel?.name,
            estNetPay = pricedEval?.netPayAmount,
            estDollarsPerHour = pricedEval?.dollarsPerHour,
            estDollarsPerMile = pricedEval?.dollarsPerMile,
            estTimeMinutes = scoredEval?.estimatedTimeMinutes,
            estOperatingCostPerMile = eval?.operatingCostPerMile,
            estFuelPerMile = fuelPerMile,
            estNonFuelPerMile = nonFuelPerMile,
            orderCount = chipCounts.takeIf { it.isNotEmpty() }?.sumOf { it ?: 1 },
            orderCountProven = orderCountProven,
            isShop = parsed.isShop.takeIf {
                parsed.orders.isNotEmpty() && parsed.orders.none { it.orderType == OrderType.UNKNOWN }
            },
            offerScope = parsed.effectiveScope.name,
            quoteBasis = parsed.quoteBasis.name,
            ambiguousJobIds = p.ambiguousJobIds,
        )
        val newCtx = ctx?.let {
            it.advance(e.occurredAt, event.metadata?.odometer)
                .bumpOutcome(e.type)
                // Capture the session-uniform frozen cpm AND its fuel/non-fuel split from any closing
                // offer that carries an evaluation (accepted/declined/timeout all reflect the same
                // economy). Keep-prior on a null (a distance-0 offer captures cpm but no split) so a
                // later good split isn't wiped — session-uniformity makes them numerically identical.
                .copy(
                    lastEvaluatedCostPerMile = eval?.operatingCostPerMile ?: it.lastEvaluatedCostPerMile,
                    lastEvaluatedFuelPerMile = fuelPerMile ?: it.lastEvaluatedFuelPerMile,
                    lastEvaluatedNonFuelPerMile = nonFuelPerMile ?: it.lastEvaluatedNonFuelPerMile,
                )
        }
        return FoldOutcome(context = newCtx, offer = offer)
    }

    /**
     * #810 B2 Tier 1 — fold a `JOB_ACCEPT_MISMATCH` tripwire (B1). It mints no record (the #810 B1
     * event is read-model-inert), so this preserves the old `else`-arm liveness advance verbatim; it
     * additionally emits an [OfferReconcileFold] the orchestrator runs against committed rows. A
     * missing/malformed payload degrades to a plain liveness advance (never a crash) — the tripwire's
     * own record-inertness is unaffected.
     */
    private fun foldJobAcceptMismatch(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val sid = e.sessionId
        val ctx = sid?.let { resolveContext(context, it, e.occurredAt).advance(e.occurredAt, event.metadata?.odometer) }
        val p = e.payload as? JobAcceptMismatchPayload
            ?: return FoldOutcome(context = ctx ?: context, skip = "JOB_ACCEPT_MISMATCH: missing/malformed payload")
        return FoldOutcome(
            context = ctx ?: context,
            offerReconcile = OfferReconcileFold(
                jobId = p.jobId,
                sessionId = sid,
                acceptedOfferHashes = p.acceptedOfferHashes,
            ),
        )
    }

    /**
     * The DASH_STOP payload's reported total, with a **stored `0.0` read as "no report" on every
     * non-summary end source** (#1030).
     *
     * `SessionStopPayload.totalEarnings` has exactly two writers (`ModeEffects`' two branches): the
     * summary-screen branch, where it is a value PARSED off the dash-summary screen, and the
     * early-offline branch, where it was the non-nullable `Session.runningEarnings` — a `Double = 0.0`
     * whose only feeders are the (dead, #1029) money parses. So a non-summary `0.0` is structurally
     * the unfilled default, never a measurement: 41 of 42 historical `early_offline` stops carry a
     * literal `"totalEarnings": 0.0`, which the DAO's `COALESCE(s.reportedEarnings, d.deliveredPay, 0)`
     * then honoured as an authoritative "$0 reported", zeroing the window's gross.
     *
     * #1030's layer-1 stamp fixes this going forward; normalizing HERE is what heals history, since
     * a refold replays those literal `0.0` payloads verbatim (hence the `PROJECTOR_VERSION` bump).
     *
     * A summary-screen `0.0` is KEPT: a parsed report of $0 is a real, if unusual, measurement. That
     * carve-out is only sound because `ParsedFields.SessionEndedFields.totalEarnings` is nullable —
     * it used to be coerced from a missed parse with `?: 0.0`, which would have fed this branch a
     * fabricated zero to trust. A missed summary parse now stamps null and falls through to the
     * context, the same as an early-offline stop.
     *
     * This is fold-time stamp normalization; [SessionReportRule] owns the effective read-side report
     * including driver overrides, mirrored by the DAO SQL.
     */
    private fun reportedEarningsOf(p: SessionStopPayload): Double? =
        p.totalEarnings?.takeIf { it > 0.0 || p.source == SessionEndSource.SUMMARY_SCREEN }

    private fun foldDashStop(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val p = e.payload as? SessionStopPayload
            ?: return FoldOutcome(context = context, skip = "DASH_STOP: missing/malformed payload")
        val sid = e.sessionId ?: p.sessionId
            ?: return FoldOutcome(context = context, skip = "DASH_STOP: no sessionId")
        val ctx = resolveContext(context, sid, e.occurredAt, platformName = p.platform)
        val odo = event.metadata?.odometer
        val newCtx = ctx.copy(
            endedAt = p.endedAt,
            endSource = p.source,
            reportedEarnings = reportedEarningsOf(p) ?: ctx.reportedEarnings,
            reportedDurationMillis = p.sessionDurationMillis ?: ctx.reportedDurationMillis,
            lastEventAt = maxOf(ctx.lastEventAt, e.occurredAt),
            lastOdometer = odo ?: ctx.lastOdometer,
        )
        // #159 F3: a session close re-resolves every job of the session (jobId null ⇒ session-level).
        // Row-sourced resolution makes this payout-less trigger recompute the SAME keys, never a
        // downgrade (B1). The offer link uses the temporal fallback here (no offer hashes on the stop).
        val resolution = StoreResolution(
            sessionId = sid,
            platform = newCtx.platform.wire,
            jobId = null,
            offerHashes = emptyList(),
        )
        return FoldOutcome(context = newCtx, resolution = resolution)
    }

    private fun SessionFoldContext.bumpOutcome(type: AppEventType): SessionFoldContext = when (type) {
        AppEventType.OFFER_ACCEPTED -> copy(offersAccepted = offersAccepted + 1)
        AppEventType.OFFER_DECLINED -> copy(offersDeclined = offersDeclined + 1)
        AppEventType.OFFER_TIMEOUT -> copy(offersTimeout = offersTimeout + 1)
        // #1119 S2: offered, neither accepted nor declined — the timeout counter, so no session column is needed.
        AppEventType.OFFER_NOT_TAKEN -> copy(offersTimeout = offersTimeout + 1)
        else -> this
    }
}

/**
 * The in-memory/hydrated context for [sid], or a synthesized `_unknown`-platform context when a
 * session-scoped event has no known DASH_START (fold started mid-session past the watermark, or
 * a lost start). A synthesized session degrades to a null-odometer / _unknown-platform row —
 * never a wrong one. [platformName] refines an `_unknown` platform when the event itself carries
 * one (DASH_STOP's #314 stamp) — whether that `_unknown` context is being synthesized here for
 * the first time, or was already synthesized by an EARLIER event in the session and is only now
 * being hydrated/matched by [sid] (a skipped/malformed DASH_START leaves the session `_unknown`
 * until its DASH_STOP arrives with the real platform; without this, the upgrade path only fired
 * for a brand-new context and an already-`_unknown` session stayed `_unknown` forever). Never
 * clobbers a REAL platform — only an `Unknown` one is eligible — and a [platformName] that itself
 * fails to resolve (or resolves back to [Platform.Unknown]) leaves the context untouched.
 *
 * `internal` top-level (not a `RecordFolds` member) so [LegFolds]'s leg-anchor handlers share the ONE
 * definition (#688 review Fix 6 file split) — a duplicate would be an SSOT divergence bug.
 */
internal fun resolveContext(
    context: SessionFoldContext?,
    sid: String,
    occurredAt: Long,
    platformName: String? = null,
): SessionFoldContext {
    val existing = context?.takeIf { it.sessionId == sid }
    if (existing != null) {
        if (existing.platform == Platform.Unknown && platformName != null) {
            val resolved = Platform.fromName(platformName)
            if (resolved != null && resolved != Platform.Unknown) {
                return existing.copy(platform = resolved)
            }
        }
        return existing
    }
    return SessionFoldContext(
        sessionId = sid,
        platform = platformName?.let { Platform.fromName(it) } ?: Platform.Unknown,
        startedAt = occurredAt,
        lastEventAt = occurredAt,
    )
}

/**
 * Advance liveness (open-session duration + inferred-close + odometer anchors). `internal` top-level so
 * both [RecordFolds] and [LegFolds] route through one definition (#688 review Fix 6).
 */
internal fun SessionFoldContext.advance(occurredAt: Long, odometer: Double?): SessionFoldContext =
    copy(
        lastEventAt = maxOf(lastEventAt, occurredAt),
        lastOdometer = odometer ?: lastOdometer,
    )

/**
 * "Does this drop carry the WHOLE receipt?" — the ONE definition of the sole-drop rule that gates
 * per-drop tip/base itemization (#528/#1033).
 *
 * The apportioner stamps a share even on a single drop (its share == the receipt total), so a null
 * share (a bare receipt with no apportionment) OR a share equal to the total is the sole-drop signal;
 * a smaller share is a stacked drop, which has no per-drop tip split. `internal` top-level so
 * [DeliveryFolds]'s completion mint and [CorrectionFolds]'s receipt re-price read one definition — a
 * duplicate would let a re-priced row's itemization disagree with the mint's.
 */
internal fun soleDropOfReceipt(dropRealizedPay: Double?, receiptTotal: Double): Boolean =
    dropRealizedPay == null || kotlin.math.abs(dropRealizedPay - receiptTotal) < 0.005
