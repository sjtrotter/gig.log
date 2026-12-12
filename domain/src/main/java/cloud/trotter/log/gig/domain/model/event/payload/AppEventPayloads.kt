package cloud.trotter.log.gig.domain.model.event.payload

import kotlinx.serialization.Serializable

import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.analytics.ExpenseCategorySerializer
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.pay.ParsedPay
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.OdometerWitness
import cloud.trotter.log.gig.domain.state.ReceiptProofGap
import cloud.trotter.log.gig.domain.state.ReceiptScope

/**
 * Rich payloads written into [cloud.trotter.log.gig.core.database.event.AppEventEntity.eventPayload]
 * at each phase-boundary. Each payload captures the full state of the phase
 * as it closed so the bubble HUD's flow-card stack can fold the event stream
 * into per-phase snapshots without joining other entities.
 *
 * `AppEventEntity.eventPayload` is a JSON `String`, so adding/removing fields
 * on these classes does not require a database migration. Old rows simply
 * deserialize into whatever fields they still have.
 */

/**
 * Marker for every typed app-event payload (#354). Lets the domain [
 * cloud.trotter.log.gig.domain.model.event.AppEvent] carry its payload as a
 * sealed type, and lets the codec dispatch exhaustively.
 */
sealed interface AppEventPayload

/**
 * Payload for `OFFER_RECEIVED` — emitted when a new offer first appears on
 * screen. Lean by design: the offer's evaluation hasn't run yet at this
 * point (the EvaluateOffer side effect fires async), so only the parsed
 * offer + identity fields are populated. The closing `OFFER_ACCEPTED` /
 * `OFFER_DECLINED` / `OFFER_TIMEOUT` event carries the rich evaluation.
 */
@Serializable
data class OfferReceivedPayload(
    val offerHash: String,
    val parsedOffer: ParsedOffer,
    val presentedAt: Long,
    val platform: String,
    val returnFlow: Flow,
    /** #1119 S2: the presentation's identity (`PendingOffer.instanceKey`); its one outcome event carries the same. */
    val offerInstanceId: String? = null,
) : AppEventPayload

/**
 * Payload for `OFFER_ACCEPTED` / `OFFER_DECLINED` / `OFFER_TIMEOUT` / `OFFER_NOT_TAKEN`.
 *
 * Carries the full offer context and evaluation. The closing event alone is
 * sufficient to render the Offer card — no need to read OFFER_RECEIVED.
 */
@Serializable
data class OfferPayload(
    val offerHash: String,
    val parsedOffer: ParsedOffer,
    val evaluation: OfferEvaluation? = null,
    val outcome: AppEventType,
    val presentedAt: Long,
    val decidedAt: Long,
    val returnFlow: Flow,
    /** Optional context — e.g. "Replaced by new offer". */
    val description: String? = null,
    /** #1119 S2: the presentation's identity (`PendingOffer.instanceKey`), one outcome per instance. */
    val offerInstanceId: String? = null,
    /** #1119 S2: the job an offer-pool link minted or joined (`OFFER_ACCEPTED` by store only). */
    val linkedJobId: String? = null,
    /** #1119 S2: the jobs this offer tied on at its store, nothing linked; set on its shift-end outcome. */
    val ambiguousJobIds: List<String> = emptyList(),
    /** #1119 S2: set when a decline was inferred rather than observed; null for an observed decline. */
    val declineEvidence: DeclineEvidence? = null,
) : AppEventPayload

/** #1119 S2: the evidence behind an inferred `OFFER_DECLINED`. */
@Serializable
enum class DeclineEvidence {
    /**
     * The confirm-decline sheet, with no card frame after its last sighting: either seen before a frame took the
     * offer off the screen with time on its countdown (however long the sheet stood, #1398), or standing until the
     * expiry timer fired (#1610).
     */
    SHEET_WINDOW,
}

/**
 * Payload for `PICKUP_NAV_STARTED`, `PICKUP_ARRIVED`, `PICKUP_CONFIRMED`.
 *
 * Each phase-boundary fills in progressively more fields:
 *   NAV_STARTED → phaseStartedAt + entry odometer + task metadata
 *   ARRIVED     → adds arrivedAt + arrival odometer
 *   CONFIRMED   → adds confirmedAt (the moment pickup→dropoff transition)
 */
@Serializable
data class PickupPayload(
    val jobId: String,
    val taskId: String,
    val storeName: String,
    val phaseStartedAt: Long,
    val arrivedAt: Long? = null,
    val confirmedAt: Long? = null,
    val odometerAtEntry: Double? = null,
    val odometerAtArrival: Double? = null,
    val deadlineMillis: Long? = null,
    val itemsRemaining: Int? = null,
    val itemsShopped: Int? = null,
    val redCardTotal: Double? = null,
    val activity: String? = null,
    /**
     * The parsed store address (#159 D4), when the pickup screen surfaced one. First-observed
     * non-null value seeds `stores.address` on the resolved entity — MERCHANT data, not customer
     * PII (fine at rest, never in INFO+ logs, P7). Null on all historical events (nullable-with-
     * default → old rows deserialize identically → no forced projector bump from this field).
     */
    val storeAddress: String? = null,
    /**
     * The job's contributing offer hashes (#159 D3, `Job.parentOfferHashes`) — the offer↔job link
     * the log otherwise lacks (`OFFER_ACCEPTED` fires before the job is minted). Enables the resolver
     * to stamp `offer_records.storeKey`/`linkedJobId` for the exact offer(s) of this job; degrades to
     * the session-scoped temporal fallback when empty (a site that can't reach the job, or a historical
     * event). NEVER used for money — the delivery `storeKey` comes from the pickup anchor, not the
     * offer. Nullable-with-default ⇒ old events deserialize identically (F12).
     */
    val jobOfferHashes: List<String> = emptyList(),
) : AppEventPayload

/**
 * Payload for `DELIVERY_NAV_STARTED`, `DELIVERY_ARRIVED`, `DELIVERY_COMPLETED`.
 *
 * `DELIVERY_COMPLETED` is the only one that carries the per-delivery pay
 * breakdown — captured from the most recent PostTask observation before
 * leaving the PostTask flow.
 */
@Serializable
data class DeliveryPayload(
    val jobId: String,
    val taskId: String,
    val storeName: String? = null,
    val customerHash: String? = null,
    val addressHash: String? = null,
    val phaseStartedAt: Long,
    val arrivedAt: Long? = null,
    val completedAt: Long? = null,
    val odometerAtEntry: Double? = null,
    /**
     * Unused since #1310 — the fold stamps the arrival odometer from the `DELIVERY_ARRIVED`
     * event's metadata; kept for payload compatibility.
     */
    val odometerAtArrival: Double? = null,
    val deadlineMillis: Long? = null,
    /** Total pay for this delivery — populated on COMPLETED. */
    val totalPay: Double? = null,
    /** Itemized pay breakdown — populated on COMPLETED. */
    val parsedPay: ParsedPay? = null,
    /**
     * This drop's attributed share of the job's combined receipt (#528 Slice A) — the exact
     * per-store tip matched to this drop plus an **equal-split** share of the lump base. The base
     * split is an honest v1 estimate (neither offer nor receipt breaks out per-order base); the
     * tip is exact when the drops map 1:1 onto the receipt's tip lines, else the whole receipt is
     * split evenly. Under the fielded one-receipt-per-job shape (DoorDash settles a stack with a
     * single end-of-job receipt), a stacked job's DELIVERY_COMPLETED rows sum EXACTLY to the receipt
     * total ([cloud.trotter.log.gig.domain.model.pay.ParsedPay.total]) in integer cents — within a
     * single [cloud.trotter.log.gig.domain.state.DropPayApportioner.apportion] call the last drop
     * absorbs the rounding remainder, and no drop double-counts the combined receipt. A platform that
     * exposes a *mid-stack* receipt (a partial or per-drop receipt that changes between completions)
     * can under-attribute — the sum degrades below the final total, never above it (tracked as a
     * #528 follow-up). Null when there is no itemized receipt to attribute (a receipt-skipped #596
     * completion, or a collapsed bare-total receipt). Computed by
     * [cloud.trotter.log.gig.domain.state.DropPayApportioner].
     */
    val dropRealizedPay: Double? = null,
    /**
     * This drop's share of the job's accepted-offer pay (#691) — an ESTIMATE, stamped
     * ONLY when the closing job was WHOLLY receipt-less (no receipt dollars anywhere on it) AND this
     * drop's own receipt inputs are absent, so a receipt-less shop delivery folds a real net row
     * instead of a $0-unattributed one. The platform's true per-drop split is unknowable without a
     * receipt, so the accepted quote is divided equally
     * ([cloud.trotter.log.gig.domain.state.DropPayApportioner.equalSplit], cents-exact
     * remainder-to-last). At the TERMINAL close (#997) that division follows a store-correspondence
     * ladder — the drop's own offer's quote when its store names exactly one, a sub-pool when it
     * names several, the minting offer's when the drop has no store, else the job-wide pool — over a
     * denominator that (#996) drops never-mintable consolidation placeholders once the job is PROVEN
     * complete. The INLINE (PostTask-exit) mint deliberately keeps the conservative job-wide pooled
     * split over the quoted orders. [offerPayAttribution] records which arm ran. See
     * [cloud.trotter.log.gig.domain.state.OfferPayFallback].
     * Null on any receipted mint, on a pay-less offer, and on all pre-#691 events
     * (nullable-with-default → old rows deserialize identically → the fold reproduces today's
     * `PayBasis.NONE` rows byte-for-byte, no `PROJECTOR_VERSION` bump). Consumed by the fold only as
     * `PayBasis.OFFER_PAY` and only when no sibling drop of this job already folded a real receipt.
     */
    val offerPayShare: Double? = null,
    /** Session running total at the moment of completion. */
    val sessionEarningsAtCompletion: Double? = null,
    /**
     * The job's contributing offer hashes (#159 D3, `Job.parentOfferHashes`) — the offer↔job link the
     * log otherwise lacks (`OFFER_ACCEPTED` fires before the job is minted). The resolver stamps
     * `offer_records.storeKey`/`linkedJobId` for the exact offer(s) of this job; degrades to the
     * temporal fallback when empty (F12). NEVER used for money. Nullable-with-default ⇒ old events
     * deserialize identically.
     */
    val jobOfferHashes: List<String> = emptyList(),
    /**
     * The accepted offer this drop's [offerPayShare] was actually **paid from** (#997) — the
     * RESOLVED attribution, not the mint-time slot stamp. Non-null only when exactly one accepted
     * offer backed the drop's store-correspondence component; null for every pooled or sub-pooled
     * share (where no single offer is the answer) and whenever no estimate was stamped.
     *
     * [jobOfferHashes] carries the whole add-on CHAIN on every row, so a job that absorbed N offers
     * was unmappable from the log alone; this names the one offer, when there is one.
     * **No fold consumer today** — deliberately, following the [jobOfferHashes] precedent (added for
     * a downstream consumer before that consumer existed): #756's settlement split, and a per-offer
     * #975 estimate-vs-reality for receipt-less stacks (a *receipt* cannot be split per offer, but a
     * per-offer ESTIMATE can). No `delivery_records` column, no schema change, no
     * `PROJECTOR_VERSION` bump. Nullable-with-default ⇒ old events deserialize identically and a
     * refold reproduces historical rows byte-for-byte.
     */
    val offerPayAttributedHash: String? = null,
    /**
     * WHICH arm of the attribution ladder produced [offerPayShare] (#997) — what makes a frozen
     * estimate row auditable ("was this drop priced from its own offer, or from a pool?"). Null when
     * no estimate was stamped. Same consumer-pending posture as [offerPayAttributedHash].
     */
    val offerPayAttribution: cloud.trotter.log.gig.domain.state.OfferPayAttribution? = null,
    /**
     * #1598: whether a receipt speaks for this drop. [ReceiptScope.PROVEN_SINGLE]: the receipt money on this
     * payload is proven to be this drop's. [ReceiptScope.UNPROVEN]: no receipt speaks for it (receipt-less or
     * unproven), and the fold reads no receipt money from it. Null = a pre-#1598 payload, folded as before.
     */
    val receiptScope: ReceiptScope? = null,
    /** #1598: the receipt evidence record (`RECEIPT_OBSERVED`) that priced this drop, when proven. */
    val receiptEvidenceId: String? = null,
) : AppEventPayload

/**
 * Payload for `TASK_UNASSIGNED` (#736) — the dasher abandoned this task by unassigning the order
 * mid-flow (via the pickup help / resolution flow). NOT a completion: no pay/miles ever attributes,
 * so the read-model's [cloud.trotter.log.gig.domain.model.event.AppEventType.TASK_UNASSIGNED]
 * routes to the projector's liveness-advance `else` arm (no `delivery_record`/`pickup_record`).
 *
 * A dedicated payload rather than reusing [PickupPayload]: an unassign can happen in EITHER phase
 * (a pickup-phase or a dropoff-phase abandon), so it carries the abandoned task's [phase] and its
 * generic identity/lifecycle anchors. All node text is already hashed/absent — [storeName] is
 * MERCHANT data (fine at rest, never emitted in an INFO+ log line, P7); no customer PII is carried.
 */
@Serializable
data class TaskUnassignedPayload(
    val jobId: String,
    val taskId: String,
    val phase: cloud.trotter.log.gig.domain.state.TaskPhase,
    /** Merchant name of the abandoned task, when known. Never in INFO+ logs (P7). */
    val storeName: String? = null,
    val arrivedAt: Long? = null,
    val startedAt: Long,
    val unassignedAt: Long,
    /** The job's contributing offer hashes (the offer↔job link), mirroring the pickup/delivery payloads. */
    val jobOfferHashes: List<String> = emptyList(),
) : AppEventPayload

/**
 * Payload for `JOB_ACCEPT_MISMATCH` (#810 B1) — emitted once when a job closes carrying MORE accepted
 * offers than accounted physical orders. This is the seq-114 invisible-unassign signal: an accepted
 * offer died without a capturable dasher-side commit surface (a support-chat unassign renders no
 * confirmation screen/click), so no `TASK_UNASSIGNED` ever fired and the seam was previously silent.
 *
 * It is a **tripwire, not a guess**: the machine does NOT mutate state, re-attribute pay, or decide
 * which offer died (that attribution is structurally ambiguous — deferred to #810 B2). The payload
 * carries only the shape of the mismatch so the desk playbook / a future review affordance can see it.
 *
 * **PII-safe by construction (P7):** `sha256` hashes and counts only — no store names, no raw text.
 * `acceptedCount`/`accountedCount` are the raw mismatch numbers (the WARN reads them); the hash lists
 * are the offer↔job and delivered-customer links, mirroring the other phase payloads.
 *
 * **Read-model-inert:** the projector routes it through the liveness `else` arm (the `TASK_UNASSIGNED`
 * precedent) — it mints no record and needs no `PROJECTOR_VERSION` bump (a new type can't exist in
 * already-folded history).
 */
@Serializable
data class JobAcceptMismatchPayload(
    val jobId: String,
    /** `job.acceptedOffers.size` — the accepted-offer count at close (the mismatch numerator). */
    val acceptedCount: Int,
    /** Distinct delivered dropoffs + distinct unassign-marked orders (the mismatch denominator). */
    val accountedCount: Int,
    /** Every offer hash that contributed to the closing job (the add-on chain). */
    val acceptedOfferHashes: List<String> = emptyList(),
    /** Customer hashes of the drops that DID deliver — the accounted, hashed customer set. */
    val deliveredCustomerHashes: List<String> = emptyList(),
    /** Never-activated TBD dropoff placeholders left outstanding at close (customer-less, undelivered). */
    val leftoverTbdPlaceholders: Int = 0,
    /** Orders the dasher explicitly unassigned via help (#736) — accounted, not part of the signal. */
    val unassignedCount: Int = 0,
) : AppEventPayload

/**
 * Payload for `MANUAL_DELIVERY` (#650) — a driver-entered missed delivery: a real drop the capture
 * pipeline never saw (an unrecognized screen, a crash, an offer taken outside the app). It is an
 * **event, never a destructive edit**: the projector folds it into a `delivery_record` (payBasis
 * `MANUAL`) exactly as it folds a captured completion, so the correction is durable, rebuild-faithful
 * (a from-zero refold reproduces it), and auditable — the `MANUAL` provenance keeps a driver's own
 * statement distinguishable from a machine capture forever.
 *
 * [pay] is the only required money field ([tip]/[miles] are optional driver knowledge); [miles] is
 * the driver's own statement of the drop's distance, NOT a partition delta off the odometer — a
 * manual delivery must not perturb the surrounding machine rows' mileage anchors on a refold.
 * [note] is driver-authored free text (driver-owned local data; never emitted in INFO+ logs, P7).
 */
@Serializable
data class ManualDeliveryPayload(
    /** The dash session this correction belongs to. */
    val sessionId: String,
    /** Driver-entered merchant name, optional. */
    val storeName: String? = null,
    /** Required — the driver's stated pay for this delivery. */
    val pay: Double,
    /** Platform-reported tip already included in [pay] (itemization only; sole-drop). */
    val tip: Double? = null,
    /**
     * Driver-entered CASH tip (#688) — the tip vocabulary's driver-attested source. Kept OUTSIDE
     * [pay] (cash is added to gross/net only at the read sites, never baked into realizedPay/net) so
     * the reconciliation's Σ-attributed stays structurally cash-free. Nullable-with-default: old
     * events deserialize identically.
     */
    val cashTip: Double? = null,
    /** When the delivery happened; v1 the caller defaults it (e.g. the session's end/start). */
    val completedAt: Long,
    /** Driver-known miles, optional — the driver's statement, not an odometer partition delta. */
    val miles: Double? = null,
    /** Driver-authored free text — driver-owned local data, never in INFO+ logs (P7). */
    val note: String? = null,
    /**
     * The accepted offer this missed delivery was added from (its `offer_records` PK), when the dasher added it from
     * an offer with no delivery. The projector stores it as `delivery_records.sourceOfferSeq` after its guards; it
     * never rewrites the offer row. Nullable-with-default: older events decode with null.
     */
    val fromOfferEventSequenceId: Long? = null,
) : AppEventPayload

/**
 * Payload for `DELIVERY_ADJUSTMENT` (#688) — a driver multi-field edit of an already-recorded
 * delivery, WIDENING [PayAdjustmentPayload] (which stays fully supported for history). It is an
 * **event, never a destructive edit**: the original `DELIVERY_COMPLETED` (or `MANUAL_DELIVERY`)
 * event and its provenance stay in the log; the projector re-applies the target `delivery_record`
 * in place inside the batch transaction. Because a correction always sequences AFTER its target, a
 * from-zero refold replays them in order and reproduces identical rows.
 *
 * Every new-value field is ALL-OPTIONAL: only the fields the driver changed are non-null, and a
 * null field leaves the target row's value untouched. The provenance rules the orchestrator applies:
 * a machine row's `payBasis` flips to `USER_CORRECTED` **iff [newPay] is non-null** (#688 VET F1 —
 * payBasis rewrites exactly when realizedPay does, so a store-name/tip/cash edit never drops an
 * "est. offer pay" disclosure); a MANUAL row stays MANUAL; cash/tip are driver-attested side columns
 * (a [newCashTip]/[newTip]-only edit touches neither basis nor net).
 *
 * There is deliberately **no `newCompletedAt`** (#688 VET F2): historically row-based time-anchor
 * hydration made timestamp edits diverge from live folds. #1108 persists a correction-immune machine
 * completion high-water mark, but does not introduce timestamp correction or reallocate prior rows.
 */
@Serializable
data class DeliveryAdjustmentPayload(
    /** PK (source `sequenceId`) of the `delivery_record` being edited. */
    val targetEventSequenceId: Long,
    /** For session attribution / liveness only — the fold never reads the target row through it. */
    val sessionId: String? = null,
    /** Driver-entered merchant name; null ⇒ unchanged. */
    val newStoreName: String? = null,
    /** New realized pay (> 0); null ⇒ unchanged. Flips a machine row to `USER_CORRECTED` (VET F1). */
    val newPay: Double? = null,
    /** New platform-reported tip already inside pay (itemization only, ≥ 0); null ⇒ unchanged. */
    val newTip: Double? = null,
    /** New driver-entered cash tip (≥ 0); null ⇒ unchanged. Side column — never touches basis/net. */
    val newCashTip: Double? = null,
    /** New driver-stated miles (≥ 0); null ⇒ unchanged. Recomputes net (no basis flip on its own). */
    val newMiles: Double? = null,
    /** Driver-authored free text — driver-owned local data, never in INFO+ logs (P7). */
    val note: String? = null,
) : AppEventPayload

/**
 * Payload for `DELIVERY_RECEIPT_REPRICE` (#1033 layer 2) — the machine's own Tier-1 correction when a
 * post-delivery receipt is EXPANDED *after* its `DELIVERY_COMPLETED` was already minted off the
 * COLLAPSED shape. A collapsed receipt carries a total but no itemization, so the completion it
 * closed was priced by the #691 `OFFER_PAY` estimate; the itemization that arrives seconds later is
 * the real receipt, and this event carries it to the fold.
 *
 * Append-only, exactly like the driver corrections: the original `DELIVERY_COMPLETED` event and its
 * provenance stay in the log untouched, and the projector re-prices the target `delivery_record` in
 * place (payBasis → [PayBasis.DROP_SHARE], net recomputed against the row's OWN frozen cost basis —
 * never re-costed by today's economy, `originalPayBasis` preserved). One event is emitted per
 * delivered drop of the job — a stacked receipt re-prices every sibling — and the shares come from
 * the SAME `DropPayApportioner.apportion` the completion mint uses, so `Σ dropRealizedPay ==
 * parsedPay.total` to the cent.
 *
 * Applied by ([jobId], [taskId]) rather than a `targetEventSequenceId`: the state machine never sees
 * sequence ids. Because the re-price always sequences AFTER its target's completion, a from-zero
 * refold replays them in order and reproduces identical rows.
 *
 * **PII (Principle 7):** money, ids and hashes only. [parsedPay]'s item `type` strings are the
 * receipt's own store forms — merchant data, driver-owned (the `payoutStoreForms` residual named on
 * `DeliveryRecordEntity` applies here too: they are merchant-shaped under the fielded DoorDash
 * receipt, and no consumer exports them).
 */
@Serializable
data class DeliveryReceiptRepricePayload(
    /** The job whose receipt was expanded — scopes the by-taskId apply. */
    val jobId: String,
    /** The delivered dropoff this event re-prices (one event per drop of [jobId]). */
    val taskId: String,
    /** The expanded receipt's total (`parsedPay.total`); the Σ invariant's right-hand side. */
    val totalPay: Double,
    /** The expanded receipt's itemization — the reason this event exists. */
    val parsedPay: ParsedPay,
    /** This drop's apportioned share of [parsedPay] (`DropPayApportioner.apportion`). */
    val dropRealizedPay: Double,
    /** The capture the expanded receipt was read from, when the observation carried one (debug). */
    val sourceCaptureId: String? = null,
    /** #1598: as [DeliveryPayload.receiptScope]; an UNPROVEN re-price is a counted skip. Null = pre-#1598. */
    val receiptScope: ReceiptScope? = null,
    /** #1598: the receipt evidence record this re-price came from. */
    val receiptEvidenceId: String? = null,
) : AppEventPayload

/**
 * Payload for `RECEIPT_OBSERVED` (#1598): one read of a post-delivery receipt, saved as evidence. It moves no
 * money; it folds into `receipt_records` only. A changed re-read of the same receipt in one episode is a new
 * [revision] of the same [evidenceId] and carries the whole record.
 *
 * **PII (Principle 7):** the same posture as [DeliveryReceiptRepricePayload] — money and the app's own ids.
 * [parsedPay]'s tip labels are the receipt's own merchant forms, already stored on [DeliveryPayload].
 */
@Serializable
data class ReceiptObservedPayload(
    val evidenceId: String,
    val revision: Int,
    /** The platform's wire id (`Platform.wire`). */
    val platform: String,
    val jobId: String,
    /** The drop the receipt appeared after. */
    val subjectTaskId: String,
    val firstSeenAt: Long,
    val observedAt: Long,
    val totalPay: Double,
    val parsedPay: ParsedPay? = null,
    val isExpanded: Boolean,
    val scope: ReceiptScope,
    /** The first proof clause an UNPROVEN read failed. */
    val proofGap: ReceiptProofGap? = null,
    val sourceCaptureId: String? = null,
) : AppEventPayload

/**
 * Payload for `PAY_ADJUSTMENT` (#650) — a driver re-price of an already-recorded delivery (a
 * mis-captured tip, a late-arriving adjustment). It is an **event, never a destructive edit**: the
 * original `DELIVERY_COMPLETED` event and its provenance stay in the log untouched; the projector
 * re-prices the target `delivery_record` in place (payBasis flips to `USER_CORRECTED`, net recomputed
 * against the row's OWN frozen cost basis — never re-costed by today's economy). Because a correction
 * always sequences AFTER its target's completion, a from-zero refold replays them in order and
 * reproduces identical rows; the `USER_CORRECTED` provenance keeps machine-vs-user distinguishable.
 */
@Serializable
data class PayAdjustmentPayload(
    /** PK (source `sequenceId`) of the `delivery_record` being re-priced. */
    val targetEventSequenceId: Long,
    /** For session attribution / liveness only — the fold never reads the target row through it. */
    val sessionId: String? = null,
    val newPay: Double,
    /** Driver-authored free text — driver-owned local data, never in INFO+ logs (P7). */
    val note: String? = null,
) : AppEventPayload

/**
 * Payload for `DELIVERY_SESSION_ASSIGN` (#660 piece 2) — a driver (re-)attribution of an orphan
 * "(No session)" delivery to its real dash session, or an UNASSIGN back to the bucket (the undo). It
 * is an **event, never a destructive edit**: the original `DELIVERY_COMPLETED`/`MANUAL_DELIVERY` event
 * and its provenance stay in the log; the projector re-attributes the target `delivery_record` in place
 * inside the batch transaction. Because a correction always sequences AFTER its target's completion (and
 * after the target session's `DASH_STOP`), a from-zero refold replays them in order and reproduces
 * identical rows/counters.
 *
 * It changes **attribution ONLY** — the projector never rewrites pay/net/tip/basis/miles/`originalPayBasis`
 * or any frozen economy column (the frozen-economics rule; categorizing never re-prices). New in this
 * correction family: an assign is guarded (movable rows only, real ENDED target session, platform
 * coherence, cash-bearing-unassign block) so a machine-attributed row is never silently moved out of its
 * source session's reconciliation.
 */
@Serializable
data class DeliverySessionAssignPayload(
    /** PK (source `sequenceId`) of the `delivery_record` being (re-)attributed. */
    val targetEventSequenceId: Long,
    /** The session to assign the row to; null ⇒ UNASSIGN back to the "(No session)" bucket (undo). */
    val newSessionId: String? = null,
    /** Driver-authored free text — driver-owned local data, never in INFO+ logs (P7). */
    val note: String? = null,
) : AppEventPayload

/** #1134 — the operations a SESSION_REPORT_CORRECTION may carry (wire strings; the codec stores them verbatim). */
object SessionReportOperation {
    const val CLEAR = "CLEAR"
    const val SET = "SET"
    const val RESTORE_MACHINE = "RESTORE_MACHINE"
}

@Serializable
data class SessionReportCorrectionPayload(
    val sessionId: String,
    /** One of [SessionReportOperation]. */
    val operation: String,
    /** Required for SET (0 ≤ value ≤ 10 000, finite); null otherwise. */
    val newReported: Double? = null,
    val note: String? = null,
) : AppEventPayload

/** #1535: the operations a SESSION_MILES_CORRECTION may carry (wire strings; the codec stores them verbatim). */
object SessionMilesOperation {
    const val SET = "SET"
    const val RESTORE_MACHINE = "RESTORE_MACHINE"
}

/** #1535: a driver's statement of a shift's miles. The machine odometer anchors are never rewritten. */
@Serializable
data class SessionMilesCorrectionPayload(
    val sessionId: String,
    /** One of [SessionMilesOperation]. */
    val operation: String,
    /** Required for SET (0 ≤ value ≤ 2 000, finite); null for RESTORE_MACHINE. */
    val newMiles: Double? = null,
    val note: String? = null,
) : AppEventPayload

/**
 * The wire vocabulary of `offer_records.outcomeResolved` (#810 B2) — the SSOT both the projector
 * writes and the read-side count-exclusion / UI derive from. A `null` column means "a normal offer /
 * not resolved"; a non-null value marks a resolved accepted orphan whose ORIGINAL `outcome` column is
 * never rewritten.
 */
object OfferOutcomeResolution {
    /** Tier 1 — the projector's store-evidence join proved a single cross-store orphan at fold time. */
    const val UNASSIGNED_INFERRED = "UNASSIGNED_INFERRED"

    /** Tier 2 — the driver attested this accepted offer was invisibly unassigned. */
    const val UNASSIGNED_ATTESTED = "UNASSIGNED_ATTESTED"
}

/**
 * Payload for `OFFER_OUTCOME_CORRECTION` (#810 B2 Tier 2) — a driver attestation of which accepted
 * offer was invisibly unassigned (the seq-114 class: an accepted offer whose job produced no matching
 * delivery and whose same-store shape the projector's Tier-1 join could NOT disambiguate). It is an
 * **event, never a destructive edit**: the original `OFFER_ACCEPTED` event and its `outcome` column
 * stay in the log; the projector stamps ONLY `offer_records.outcomeResolved` on the target row inside
 * the batch transaction. Because a correction always sequences AFTER its target's `OFFER_ACCEPTED`
 * (and after the `JOB_ACCEPT_MISMATCH` that surfaced it), a from-zero refold replays it in order and
 * reproduces the identical stamp.
 *
 * It changes **outcome-resolution ONLY** — never pay/net/score or any frozen estimate column. The
 * target is identified by the offer_record PK ([targetOfferEventSequenceId] = the source
 * `OFFER_ACCEPTED` event's `sequenceId`), the same by-PK convention as the delivery corrections.
 */
@Serializable
data class OfferOutcomeCorrectionPayload(
    /** PK (source `OFFER_ACCEPTED` `sequenceId`) of the `offer_record` being resolved. */
    val targetOfferEventSequenceId: Long,
    /**
     * The resolution to stamp — [OfferOutcomeResolution.UNASSIGNED_ATTESTED], or **null to UNDO**
     * (clear a prior attestation back to a normal counted accept). Only these two shapes are valid;
     * the projector guards an unknown value.
     */
    val resolvedOutcome: String? = null,
    /** Driver-authored free text — driver-owned local data, never in INFO+ logs (P7). */
    val note: String? = null,
) : AppEventPayload

/** Wire values for [SessionStartPayload.source] (#366) — mirrors [SessionEndSource]. */
object SessionStartSource {
    /** Normal user-initiated start. */
    const val INTERACTION = "interaction"

    /** Session resurrected by crash recovery. */
    const val RECOVERY = "recovery"
}

/** Payload for `DASH_START`. */
@Serializable
data class SessionStartPayload(
    val sessionId: String,
    val platform: String,
    val startedAt: Long,
    /** One of [SessionStartSource]. */
    val source: String,
    val startScreen: String,
) : AppEventPayload

/**
 * Payload for `DASH_PAUSED`. The platform's reported pause countdown is
 * captured so the card stack can render a frozen "paused for Xm Ys" view.
 */
@Serializable
data class SessionPausedPayload(
    val sessionId: String?,
    val pausedAt: Long,
    val remainingText: String? = null,
    val remainingMillis: Long? = null,
    /**
     * The platform's enum name (e.g. "DoorDash"), stamped at the mint site (#314). Hardens the
     * log so a session-scoped fold can resolve platform without a prior DASH_START in the same
     * batch — the projector still prefers the session context, this is a self-contained fallback.
     * JSON-only field: adding it needs no Room migration (`AppEventEntity.eventPayload` is text).
     */
    val platform: String? = null,
) : AppEventPayload

/** Wire values for [SessionStopPayload.source]. Kept as strings on the payload
 *  (domain is gson-free); these are the single source of truth on the Kotlin side. */
object SessionEndSource {
    /** The dash-summary screen was observed — rich totals populated. */
    const val SUMMARY_SCREEN = "summary_screen"
    /** Went offline without a summary (grace expiry / early offline) — thin. */
    const val EARLY_OFFLINE = "early_offline"
    /** The dasher ended the shift by hand in gig.log (#1533). */
    const val MANUAL = "manual"
    /**
     * Never on a payload: the projector's close of a crash-orphaned shift when the next one starts
     * (`session_records.endSource`). A real stop for that shift later replaces it (#1708).
     */
    const val INFERRED = "inferred"
}

/**
 * Payload for `DASH_STOP`.
 *
 * When the dash ends on a SessionEnded summary screen, the full earnings
 * picture is populated. When it ends via an early offline transition without
 * a summary screen, only the `source` field is set — the card UI shows an
 * "incomplete" badge for that case.
 */
@Serializable
data class SessionStopPayload(
    val sessionId: String?,
    val endedAt: Long,
    /** One of [SessionEndSource]. */
    val source: String,
    val totalEarnings: Double? = null,
    val sessionDurationMillis: Long? = null,
    val offersAccepted: Int? = null,
    val offersTotal: Int? = null,
    val weeklyEarnings: Double? = null,
    /**
     * The platform's enum name (e.g. "DoorDash"), stamped at the mint site (#314). Recovers the
     * session-miles capture gap's platform half for a session whose DASH_START predates the fold
     * watermark — a self-contained fallback; the projector still prefers the session context.
     * JSON-only field: adding it needs no Room migration (`AppEventEntity.eventPayload` is text).
     */
    val platform: String? = null,
    /**
     * #1708: the shift's last online evidence and its odometer total, frozen when a stale silence armed the end
     * (`PendingDestructive.mileageCutoff`). The fold measures the shift to this total instead of the event's
     * execution-time `metadata.odometer`; a present cutoff with a null total means the reading was missing, so the
     * shift's miles are unknown. Null on every other stop and on every stop written before #1708 (the metadata stamp
     * applies, as before). JSON-only field: no Room migration.
     */
    val mileageCutoff: OdometerWitness? = null,
) : AppEventPayload

@Serializable
data class ExpenseLoggedPayload(
    val sessionId: String?,
    @Serializable(with = ExpenseCategorySerializer::class) val category: ExpenseCategory,
    val amount: Double,
    val note: String? = null,
    val vehicleId: String? = null,
) : AppEventPayload

@Serializable
data class FuelFillupPayload(
    val sessionId: String?,
    val totalAmount: Double,
    val gallons: Double? = null,
    /** The app's GPS lifetime total at the fill-up, not a typed car odometer reading. */
    val odometerMiles: Double? = null,
    val vehicleId: String? = null,
) : AppEventPayload

@Serializable
data class LedgerEntryVoidedPayload(val targetEventSequenceId: Long) : AppEventPayload

/**
 * Payload for `MANUAL_DELIVERY_REMOVED` (#1517): the dasher removes a delivery they added by hand. [targetEventSequenceId]
 * is the `MANUAL_DELIVERY` event's sequence id (the delivery row's PK); [sessionId] is that delivery's shift. The
 * projector deletes the row and lowers the shift's counts; the original event stays in the log. [note] is
 * driver-authored text, never in INFO+ logs (P7).
 */
@Serializable
data class ManualDeliveryRemovedPayload(
    val targetEventSequenceId: Long,
    val sessionId: String,
    val note: String? = null,
) : AppEventPayload

/** Which saved vehicle drove a dash; the event itself has no session attribution. */
@Serializable
data class DashVehiclePayload(
    val sessionId: String,
    /** Null when no vehicle can be named at the dash's start. */
    val vehicleId: String?,
    val gpsTotalMiles: Double?,
    /** A DashVehicleKind name; unknown values are read as SWAP. */
    val kind: String,
) : AppEventPayload

/** The typed car miles and the app's own GPS stamp, without session or platform attribution. */
@Serializable
data class OdometerReadingPayload(
    val vehicleId: String,
    val readingMiles: Int,
    val gpsTotalMiles: Double? = null,
) : AppEventPayload
