package cloud.trotter.log.gig.core.database.analytics

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable analytics read-model row — one per **closing** offer event (#314):
 * `OFFER_ACCEPTED` / `OFFER_DECLINED` / `OFFER_TIMEOUT`. The closing `OfferPayload`
 * alone carries `parsedOffer + evaluation + outcome + presentedAt + decidedAt`, so
 * `OFFER_RECEIVED` rows are skipped (an offer that never closed produces no record).
 *
 * The primary key is the source event's `sequenceId` (provenance + idempotency).
 * The `est*` fields are a **frozen decision snapshot** — legitimately frozen,
 * because this row records "what the verdict said at decision time", unlike a
 * realized-net cache. This is the Phase-4 Decisions tab's entire input (offer
 * funnel, value-of-saying-no, score-vs-outcome).
 */
@Entity(
    tableName = "offer_records",
    indices = [
        Index("decidedAt"),                       // period predicates
        Index(value = ["platform", "decidedAt"]), // per-platform periods
        Index("sessionId"),
        Index("offerHash"),
        Index("linkedJobId"),   // resolution's persistent claimed-offer set (#159 F4)
    ]
)
data class OfferRecordEntity(
    /** sequenceId of the source closing offer event — provenance AND idempotency. */
    @PrimaryKey val eventSequenceId: Long,
    val sessionId: String?,
    /** Platform.wire, resolved from session context. */
    val platform: String,
    val offerHash: String,
    /**
     * "OFFER_ACCEPTED" | "OFFER_DECLINED" | "OFFER_TIMEOUT" | "OFFER_NOT_TAKEN" (AppEventType.name; #1119 S2 adds the last).
     * #1606: the dasher's tie answer rewrites a not-taken or demoted declined row to "OFFER_ACCEPTED" (the row's source
     * event keeps the original) and its undo restores it.
     */
    val outcome: String,
    val presentedAt: Long,
    val decidedAt: Long,

    // From parsedOffer:
    val payAmount: Double?,
    val distanceMiles: Double?,
    val itemCount: Int,
    val merchantName: String?,

    // Frozen estimate snapshot from evaluation (a DECISION record, legitimately frozen):
    val score: Double?,
    val action: String?,
    val quality: String?,
    val estNetPay: Double?,
    val estDollarsPerHour: Double?,
    val estDollarsPerMile: Double?,
    val estTimeMinutes: Double?,
    val estOperatingCostPerMile: Double?,
    /**
     * Fuel component of [estOperatingCostPerMile] (per-mile) = `fuelCostEstimate ÷ distanceMiles`;
     * null when distance ≤ 0. Persisted so the delivery fold's fuel/non-fuel split basis rehydrates
     * on a mid-session restart from the same offer row as the cpm — rebuild-stable (#659).
     */
    val estFuelPerMile: Double? = null,
    /** Non-fuel component of [estOperatingCostPerMile] (per-mile) = `nonFuelCostEstimate ÷ distanceMiles` (#659). */
    val estNonFuelPerMile: Double? = null,

    // ── Store entity resolution (#159, v12) ─────────────────────────────────
    /**
     * The PRIMARY store of the offer (first order's hint) for single-store offers; null for multi-store
     * offers in v1 (a per-order offer↔store bridge is phase 2). Stamped by resolution when the offer is
     * linked to a job AND its `merchantName` agrees by brand token with a resolved pickup anchor (F4).
     */
    val storeKey: String? = null,
    /**
     * The persistent claimed-offer set (#159 F4). Stamped at resolution when this offer is linked to a
     * job (exact via `jobOfferHashes`, or the brand-token-guarded temporal fallback). Survives batch
     * boundaries and is refold-deterministic, so the temporal fallback's "not already claimed" test is a
     * durable `linkedJobId IS NULL OR = thisJob` predicate, not an ephemeral in-memory set. Never used
     * for money.
     */
    val linkedJobId: String? = null,

    // ── Orphan-offer resolution (#810 B2, v15) ──────────────────────────────
    /**
     * The resolved fate of an ACCEPTED offer whose job produced no matching delivery — the
     * invisible-unassign class (#810). Null for every normal offer; non-null ONLY on an accepted
     * orphan that has been resolved, and the ORIGINAL [outcome] column is never rewritten (provenance
     * stays visible — the #688 edit-trail pattern). Two values:
     *  - `"UNASSIGNED_INFERRED"` — Tier 1, the projector's store-evidence join proved a single
     *    cross-store orphan at fold time (`JobAcceptMismatchResolver`).
     *  - `"UNASSIGNED_ATTESTED"` — Tier 2, the driver attested it via an `OFFER_OUTCOME_CORRECTION`.
     * Read-side offer counts (the Decisions tab funnel + score aggregates) exclude rows where this is
     * non-null, so a resolved orphan no longer inflates `accepted`/`received`. Null again ⇒ undo.
     */
    val outcomeResolved: String? = null,
    val orderCount: Int? = null,
    /** Every parsed entry proves one order (a store name or a type chip explicitly counting 1). */
    val orderCountProven: Boolean? = null,
    val isShop: Boolean? = null,

    // ── Shift timeline (#1516, v23) ─────────────────────────────────────────
    /** `ParsedOffer.effectiveScope.name` (`STANDALONE` / `ADD_ON`); null on rows folded before projector 18. */
    val offerScope: String? = null,
    /** `ParsedOffer.quoteBasis.name` (`TOTAL` / `INCREMENTAL`); null on rows folded before projector 18. */
    val quoteBasis: String? = null,

    // ── Shift checks (#1517, v24) ───────────────────────────────────────────
    /**
     * When a `TASK_UNASSIGNED` named this accepted offer's job (its `jobOfferHashes`): the first such unassign's
     * `unassignedAt`. Null otherwise and on rows folded before projector 19. The [outcome] column is never rewritten.
     */
    val unassignedAt: Long? = null,

    // ── Offer pool (#1119 S2, v26) ──────────────────────────────────────────
    /**
     * The jobs this offer tied on at its store (the pool linked nothing): a JSON string array via `StringListColumn`,
     * null when none. Set on an `OFFER_NOT_TAKEN` (or a demoted, inferred `OFFER_DECLINED`); null on every other row
     * and on all history, which cannot hold a tie.
     */
    val ambiguousJobIds: String? = null,
)
