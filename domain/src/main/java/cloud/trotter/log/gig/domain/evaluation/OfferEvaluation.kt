package cloud.trotter.log.gig.domain.evaluation

import cloud.trotter.census.contract.sha256OrNull
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable

data class OfferEvaluation(
    val action: OfferAction,
    val score: Double,
    val qualityLevel: OfferQuality,
    /** Gross pay as shown on the offer screen; a `0.0` placeholder when [payKnown] is false. */
    val payAmount: Double,
    /** Estimated fuel cost for this offer's route. Zero for non-fuel vehicle classes. */
    val fuelCostEstimate: Double,
    /**
     * Estimated non-fuel operating cost for this offer's route:
     * tires + oil + brakes + fluids + misc + depreciation + insurance +
     * registration + phone. Amortized per-mile.
     */
    val nonFuelCostEstimate: Double = 0.0,
    /** [fuelCostEstimate] + [nonFuelCostEstimate]. */
    val totalOperatingCost: Double = 0.0,
    /** Total operating cost per mile from the user's economy profile. */
    val operatingCostPerMile: Double = 0.0,
    /** Net pay after all operating costs: [payAmount] - [totalOperatingCost]. */
    val netPayAmount: Double,
    val distanceMiles: Double,
    /** Net dollars per mile ([netPayAmount] / [distanceMiles]). */
    val dollarsPerMile: Double,
    /** Net implied hourly rate. */
    val dollarsPerHour: Double,
    /** Estimated time for this offer in minutes, based on [UserEconomy] constants. */
    val estimatedTimeMinutes: Double,
    val itemCount: Double,
    val merchantName: String,
    /**
     * True when the user's [UserEconomy] still has at least one field at its
     * vehicle-class / built-in default. Surfaces a "(default)" hint in the UI.
     */
    val isUsingDefaults: Boolean = false,
    /**
     * Caveat messages about unrealistic rule targets. Empty when all targets are reasonable.
     * Shown to the user when configuring rules so they understand why offers are being declined.
     */
    val warnings: List<String> = emptyList(),
    /**
     * #823 Phase 2 — the handling term of [estimatedTimeMinutes] as priced at accept time
     * (shop items ÷ pace floored at the base, plus the non-shop legs' base); the arrival
     * correction swaps THIS term, never the drive term. Nullable + default so persisted
     * evaluations and fixtures are unaffected.
     */
    val handlingMinutes: Double? = null,
    val nonShopLegs: Int = 0,
    /**
     * #823 Phase 2 — the pace and base this evaluation was priced with; the arrival correction re-prices the
     * handling term from THESE, never from a later economy, so only the item count moves.
     */
    val pricedShopItemsPerMinute: Double? = null,
    /** See [pricedShopItemsPerMinute] for the accept-time pricing contract. */
    val pricedBasePickupMinutes: Double? = null,
    val quoteBasis: OfferQuoteBasis = OfferQuoteBasis.TOTAL,
    /** Raw platform delta, never a completion estimate. */
    val incrementalMinutes: Long? = null,
    /**
     * False when the offer's pay never parsed (#1733). Defaults to true so an evaluation stored before the field
     * existed still deserializes; [scoredFor] adds the parsed-pay check that such an evaluation needs.
     */
    val payKnown: Boolean = true,
) {
    /**
     * True for a TOTAL quote evaluated against a positive parsed distance. Costs, net, rates,
     * time and score may then be consumed as measurements. INCREMENTAL quotes keep real raw
     * distance but have no derived metrics; preference verdicts still apply.
     *
     * False when the offer's distance never parsed (#936). Those fields are then `0.0`
     * PLACEHOLDERS meaning *unknown*, not measurements: [netPayAmount] is gross (no cost was
     * deducted) and the verdict is [OfferQuality.UNKNOWN]/[OfferAction.NOTHING]. Any surface that
     * renders or speaks a per-mile / per-hour / distance figure must check this first and show its
     * "unknown" affordance instead — printing the zeros would quote a rate we never computed.
     * ([operatingCostPerMile] is exempt: it is the economy profile's own rate, not distance-derived.)
     */
    val hasDistanceMetrics: Boolean get() = quoteBasis == OfferQuoteBasis.TOTAL && distanceMiles > 0.0

    /**
     * True when [netPayAmount], [dollarsPerMile], [dollarsPerHour] and [score] are measurements: the distance figures
     * are ([hasDistanceMetrics]) and the pay parsed ([payKnown]). When the pay never parsed (#1733) the evaluator
     * returns the no-verdict shape, as for a missing distance: action NOTHING, quality UNKNOWN, and those fields
     * `0.0` PLACEHOLDERS meaning *unknown*. Distance, operating cost and time stay computed, since none of them
     * depends on pay, so their reads keep [hasDistanceMetrics]. Any surface that renders, speaks or stores a
     * net, a per-mile or per-hour rate or a score checks this first; scoring a missing pay as `$0` once froze a
     * fabricated loss and a DECLINE verdict.
     */
    val hasPayMetrics: Boolean get() = hasDistanceMetrics && payKnown
}

/**
 * #1239: the identity of this evaluation, the sha256 of its serialized form. The evaluator and its configuration carry
 * no version of their own, so the evaluation they produced is the provenance an offer tap records: an automated tap
 * carries the version of the evaluation its offer held when the tap was armed, and the outcome event's own
 * `evaluation` yields the same value through this function. Null when the digest fails.
 */
fun OfferEvaluation.version(): String? =
    runCatching { sha256OrNull(VersionJson.encodeToString(OfferEvaluation.serializer(), this)) }.getOrNull()

/** Encodes a non-finite figure instead of throwing, as the default [Json] would. */
private val VersionJson = Json { allowSpecialFloatingPointValues = true }

/**
 * This evaluation when its pay-derived figures ([OfferEvaluation.hasPayMetrics]) are measurements of [offer], else
 * null. The parsed-pay check covers an evaluation stored before #1733: it scored a missing pay as `$0` and carries
 * no `payKnown` field, so it reads as pay known. A null [offer] leaves the flag alone.
 */
fun OfferEvaluation.scoredFor(offer: ParsedOffer?): OfferEvaluation? =
    takeIf { it.hasPayMetrics && (offer == null || offer.payAmount != null) }

/**
 * This evaluation with the verdict stored history should carry for [offer]. An evaluation made before #1733 scored a
 * missing pay as `$0`, so its score-derived verdict (a DECLINE, a BAD) is fabricated; only a pay-independent verdict
 * (shopping off, protect, a blocked store) stands, and anything else reads as no verdict, the shape the evaluator
 * returns now. An evaluation of an offer whose pay parsed is returned unchanged.
 */
fun OfferEvaluation.withVerdictFor(offer: ParsedOffer): OfferEvaluation =
    if (quoteBasis == OfferQuoteBasis.TOTAL && offer.payAmount == null && qualityLevel !in PAY_INDEPENDENT_VERDICTS) {
        copy(action = OfferAction.NOTHING, qualityLevel = OfferQuality.UNKNOWN)
    } else this

private val PAY_INDEPENDENT_VERDICTS = setOf(OfferQuality.SHOP_DECLINED, OfferQuality.PROTECTED, OfferQuality.BLOCKED)

/**
 * #1729: the miles a record and a card show for [this] offer: the [evaluation]'s distance when the offer parsed a
 * positive distance and the evaluation measured one, else the parsed miles. The two differ only for an offer whose
 * rule declares `distanceBasis: "delivery_leg"`, whose evaluation includes the drive to the store; for every other
 * offer the evaluation's distance IS the parsed one, so nothing changes. The event keeps the platform's own figure in
 * [ParsedOffer.distanceMiles].
 */
fun ParsedOffer.evaluatedMiles(evaluation: OfferEvaluation?): Double? {
    val parsed = distanceMiles?.takeIf { it > 0.0 } ?: return distanceMiles
    return evaluation?.takeIf { it.hasDistanceMetrics }?.distanceMiles ?: parsed
}
