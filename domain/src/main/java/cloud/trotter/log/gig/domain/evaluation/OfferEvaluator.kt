package cloud.trotter.log.gig.domain.evaluation

import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.offer.story.RuleHit
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer

class OfferEvaluator() {

    fun evaluate(offer: ParsedOffer, config: EvaluationConfig): OfferEvaluation {

        val economy = config.userEconomy
        // #1733: an unread pay is not a $0 offer. `grossPay` is the 0.0 placeholder [OfferEvaluation.payAmount] needs,
        // every figure derived from it below is gated on [payKnown], and a TOTAL quote gets no verdict (step 3c).
        val payKnown = offer.payAmount != null
        val grossPay = offer.payAmount ?: 0.0
        val activeRules = config.rules.filter { it.isEnabled }
        val offerStoreNames = offer.orders.map { it.storeName.lowercase().trim() }.toSet()
        val activeMerchantRules = activeRules.filterIsInstance<ScoringRule.MerchantRule>()
        // #1121: these distance-independent policies retain the #936 precedence for every basis.
        val hits = OfferRules.hits(offer, config)
        val preferenceVerdict = when {
            RuleHit.SHOPPING_OFF in hits -> OfferQuality.SHOP_DECLINED
            RuleHit.PROTECT_RATE in hits -> OfferQuality.PROTECTED
            RuleHit.BLOCKED_STORE in hits -> OfferQuality.BLOCKED
            else -> null
        }
        // Marginal-route context is absent: preserve a preference verdict, but derive no metrics.
        if (offer.quoteBasis == OfferQuoteBasis.INCREMENTAL) {
            return OfferEvaluation(
                action = when (preferenceVerdict) {
                    OfferQuality.SHOP_DECLINED, OfferQuality.BLOCKED -> OfferAction.DECLINE
                    OfferQuality.PROTECTED -> OfferAction.ACCEPT
                    else -> OfferAction.NOTHING
                },
                score = if (preferenceVerdict == OfferQuality.PROTECTED) 100.0 else 0.0,
                qualityLevel = preferenceVerdict ?: OfferQuality.UNKNOWN,
                payAmount = grossPay, distanceMiles = offer.distanceMiles ?: 0.0,
                fuelCostEstimate = 0.0, netPayAmount = grossPay,
                dollarsPerMile = 0.0, dollarsPerHour = 0.0, estimatedTimeMinutes = 0.0,
                operatingCostPerMile = economy.operatingCostPerMile,
                itemCount = offer.itemCount.toDouble(), merchantName = offer.displayStoreText,
                quoteBasis = offer.quoteBasis, incrementalMinutes = offer.timeToCompleteMinutes,
                isUsingDefaults = economy.isUsingDefaults, payKnown = payKnown,
            )
        }
        // #936: distance is the denominator of every cost and rate metric below, so the old
        // `?: 1.0` fallback fabricated a favorable one-mile trip for an offer whose distance
        // never parsed — near-zero operating cost, near-zero drive time, an inflated $/hr — i.e.
        // it biased the verdict toward ACCEPT precisely when its input was least trustworthy.
        // That was the one fail-toward-ACCEPT default in a codebase whose pay fallback (`?: 0.0`,
        // above) correctly fails toward DECLINE. The sentinel is now 0.0 ("no distance"), so
        // nothing is invented: [hasDistance] gates the rate metrics, and an offer that would
        // otherwise be SCORED without a distance returns the no-verdict evaluation below instead.
        // A parsed 0.0 is treated identically — per-mile and per-hour are undefined either way.
        // #1733 retired that pay fallback's DECLINE lean too: a missing pay now gets no verdict (step 3c).
        val dist = offer.distanceMiles?.takeIf { it > 0.0 } ?: 0.0
        val hasDistance = dist > 0.0
        val items = offer.itemCount.toDouble()

        // Operating cost — full breakdown (fuel + tires + oil + brakes + fluids +
        // misc + depreciation + amortized fixed costs + phone) and net pay. Net pay
        // routes through the NetProfit SSOT (#5) so the live home-screen glance and
        // this verdict share one definition; the fuel/non-fuel split is kept for the
        // OfferEvaluation breakdown fields.
        val fuelCost = dist * economy.fuelCostPerMile
        val nonFuelCost = dist * economy.nonFuelCostPerMile
        val operatingCost = fuelCost + nonFuelCost
        // #1733: with no pay there is no net, only the cost; net and both rates are 0.0 placeholders.
        val netPay = if (payKnown) NetProfit.net(grossPay, dist, economy.operatingCostPerMile) else 0.0

        // Time estimate = whole-route drive + handling (#556). Handling for a Shop & Deliver order
        // is its item count at the dasher's effective shopping pace (items/min — already absorbs
        // in-store + checkout + ID-check + wait), floored at the base overhead so a tiny/unparsed
        // shop can't under-count; a non-shop leg keeps the flat base. The old flat base for ALL
        // offers estimated a 25-item grocery run at ~15 min → the ~$116/hr bug.
        val driveMinutes = dist * economy.effectiveAvgMinutesPerMile
        val isShop = offer.isShop
        // #823 Phase 1: a units-denominated shop count (DoorDash "(64 units)") over-states the
        // physical item count the #556 pace model is calibrated on, so convert units→items-equivalent
        // (units × the learned per-platform items:units ratio) for the HANDLING term only. An
        // items-denominated / estimated / non-shop count is unchanged (ratio not applied). Only the
        // TIME estimate uses this; [items] (below, for scoring + the surfaced OfferEvaluation.itemCount)
        // stays the platform-shown number — the card/TTS show what DoorDash said, not a faked items count.
        val handlingItems = if (offer.itemCountIsUnits) items * economy.effectiveItemsPerUnitRatio else items
        val nonShopLegs = if (isShop) offer.orders.count { !it.orderType.isShoppingOrder } else 0
        val handlingMinutes = if (isShop) {
            maxOf(handlingItems / economy.effectiveShopItemsPerMinute, economy.effectiveBasePickupMinutes) +
                nonShopLegs * economy.effectiveBasePickupMinutes
        } else {
            // #1113 — handling is per ORDER: a two-order non-shop stack carries two base overheads
            // (the pre-#1113 single base priced 26/40 fielded two-order offers as one pickup+dropoff).
            economy.effectiveBasePickupMinutes * maxOf(1, offer.orders.size)
        }
        val estTimeMinutes = driveMinutes + handlingMinutes
        val estTimeHours = estTimeMinutes / 60.0

        // Metrics operate on net pay (same NetProfit SSOT; 0.0 when the
        // denominator is undefined, preserving the prior scoring behavior).
        // #936: with no distance, [dist] is 0.0 so `perMile` is already undefined → 0.0, but
        // `estTimeHours` still carries the handling term — dividing by it would quote an hourly
        // rate off a route whose drive leg is unknown. Gate it, so both rates read as the 0.0
        // "unknown" placeholder that [OfferEvaluation.hasDistanceMetrics] tells consumers about.
        val dpm = if (payKnown) NetProfit.perMile(netPay, dist) ?: 0.0 else 0.0
        val activeHourly = if (hasDistance && payKnown) NetProfit.perHour(netPay, estTimeHours) ?: 0.0 else 0.0

        // #882: the ONE display-store SSOT ([ParsedOffer.displayStoreText]) — the joined order
        // stores exactly as before, except that a card whose rule parsed its own headline store
        // AND yielded fewer than two distinct order stores shows that headline instead. That is
        // the Uber multi-order card, whose per-order store name is the type chip held for #830
        // identity; DoorDash parses no headline store, so its merchants string is unchanged.
        val merchants = offer.displayStoreText.takeIf { it.isNotBlank() } ?: "Unknown Store"

        // Shopping opt-out (#762 D12): if the dasher turned off shopping orders, a shop-for-items
        // offer is a capability constraint (no Red Card / won't shop), so hard-decline it BEFORE any
        // other verdict — including protect-stats. Placed first so the Settings toggle's promise ("If
        // off, Red Card orders are auto-declined") is literally true in every mode. Only the DECLINE
        // *verdict* is set here; the actual auto-decline is the app-owned automation gate consuming
        // this action downstream (rules never actuate, #425). A non-shop offer is unaffected.
        if (preferenceVerdict == OfferQuality.SHOP_DECLINED) {
            return OfferEvaluation(
                action = OfferAction.DECLINE,
                score = 0.0,
                qualityLevel = OfferQuality.SHOP_DECLINED,
                payAmount = grossPay,
                fuelCostEstimate = fuelCost,
                nonFuelCostEstimate = nonFuelCost,
                totalOperatingCost = operatingCost,
                operatingCostPerMile = economy.operatingCostPerMile,
                netPayAmount = netPay,
                distanceMiles = dist,
                dollarsPerMile = dpm,
                dollarsPerHour = activeHourly,
                estimatedTimeMinutes = estTimeMinutes,
                handlingMinutes = handlingMinutes,
                nonShopLegs = nonShopLegs,
                pricedShopItemsPerMinute = economy.effectiveShopItemsPerMinute,
                pricedBasePickupMinutes = economy.effectiveBasePickupMinutes,
                itemCount = items,
                merchantName = merchants,
                isUsingDefaults = economy.isUsingDefaults,
                payKnown = payKnown,
            )
        }

        if (preferenceVerdict == OfferQuality.PROTECTED) {
            return OfferEvaluation(
                action = OfferAction.ACCEPT,
                score = 100.0,
                qualityLevel = OfferQuality.PROTECTED,
                payAmount = grossPay,
                fuelCostEstimate = fuelCost,
                nonFuelCostEstimate = nonFuelCost,
                totalOperatingCost = operatingCost,
                operatingCostPerMile = economy.operatingCostPerMile,
                netPayAmount = netPay,
                distanceMiles = dist,
                dollarsPerMile = dpm,
                dollarsPerHour = activeHourly,
                estimatedTimeMinutes = estTimeMinutes,
                handlingMinutes = handlingMinutes,
                nonShopLegs = nonShopLegs,
                pricedShopItemsPerMinute = economy.effectiveShopItemsPerMinute,
                pricedBasePickupMinutes = economy.effectiveBasePickupMinutes,
                itemCount = items,
                merchantName = merchants,
                isUsingDefaults = economy.isUsingDefaults,
                payKnown = payKnown,
            )
        }

        // --- 3. Filter Active Rules ---
        // No rules enabled is NOT a parse error (#366): parsing succeeded, so
        // return the REAL economics with an explicit no-verdict quality —
        // the old branch zeroed everything and claimed "Error Parsing Offer".
        if (activeRules.isEmpty()) {
            return OfferEvaluation(
                action = OfferAction.NOTHING,
                score = 0.0,
                qualityLevel = OfferQuality.UNKNOWN,
                payAmount = grossPay,
                fuelCostEstimate = fuelCost,
                nonFuelCostEstimate = nonFuelCost,
                totalOperatingCost = operatingCost,
                operatingCostPerMile = economy.operatingCostPerMile,
                netPayAmount = netPay,
                distanceMiles = dist,
                dollarsPerMile = dpm,
                dollarsPerHour = activeHourly,
                estimatedTimeMinutes = estTimeMinutes,
                handlingMinutes = handlingMinutes,
                nonShopLegs = nonShopLegs,
                pricedShopItemsPerMinute = economy.effectiveShopItemsPerMinute,
                pricedBasePickupMinutes = economy.effectiveBasePickupMinutes,
                itemCount = items,
                merchantName = merchants,
                isUsingDefaults = economy.isUsingDefaults,
                payKnown = payKnown,
            )
        }

        // --- 3a. Process Merchant Rules ---
        // BLOCK: hard decline before any scoring
        if (preferenceVerdict == OfferQuality.BLOCKED) {
            return OfferEvaluation(
                action = OfferAction.DECLINE,
                score = 0.0,
                qualityLevel = OfferQuality.BLOCKED,
                payAmount = grossPay,
                fuelCostEstimate = fuelCost,
                nonFuelCostEstimate = nonFuelCost,
                totalOperatingCost = operatingCost,
                operatingCostPerMile = economy.operatingCostPerMile,
                netPayAmount = netPay,
                distanceMiles = dist,
                dollarsPerMile = dpm,
                dollarsPerHour = activeHourly,
                estimatedTimeMinutes = estTimeMinutes,
                handlingMinutes = handlingMinutes,
                nonShopLegs = nonShopLegs,
                pricedShopItemsPerMinute = economy.effectiveShopItemsPerMinute,
                pricedBasePickupMinutes = economy.effectiveBasePickupMinutes,
                itemCount = items,
                merchantName = merchants,
                isUsingDefaults = economy.isUsingDefaults,
                payKnown = payKnown,
            )
        }

        // --- 3b. No distance ⇒ NO VERDICT (#936) ---
        // Every metric from here on is a rate over distance, so scoring an unparsed-distance offer
        // would score a fabricated trip. The three verdicts ABOVE this point are deliberately left
        // in front of it because they are distance-INDEPENDENT decisions that must stay true in
        // every mode: the shopping opt-out is a capability constraint (#762 D12), protect-stats
        // accepts everything, and a BLOCK-listed merchant is a hard decline. This mirrors the
        // no-scoring-rules return above — action NOTHING, score 0, quality UNKNOWN — and carries
        // only the HONEST economics: real gross pay, and the real per-mile operating rate (a
        // profile constant, not distance-derived, and load-bearing downstream — the analytics
        // projector freezes it as the session cpm, so zeroing it would make a delivery in this
        // session look cost-free). Every distance-derived figure is the explicit 0.0 "unknown"
        // placeholder — no cost is deducted, so `netPayAmount` is gross, NOT a 1-mile net — and
        // consumers branch on [OfferEvaluation.hasDistanceMetrics] instead of rendering the zeros.
        // `estimatedTimeMinutes` is the one field kept as computed: it is the HANDLING term only
        // (the drive leg is 0 with no distance), which is a real, if incomplete, floor and is the
        // fallback `JobAcceptFlow` reads for an accepted job's ETA. It is not a rate, so it cannot
        // flatter a verdict; the analytics fold records it as null alongside the other estimates.
        if (!hasDistance) {
            return OfferEvaluation(
                action = OfferAction.NOTHING,
                score = 0.0,
                qualityLevel = OfferQuality.UNKNOWN,
                payAmount = grossPay,
                fuelCostEstimate = 0.0,
                nonFuelCostEstimate = 0.0,
                totalOperatingCost = 0.0,
                operatingCostPerMile = economy.operatingCostPerMile,
                netPayAmount = grossPay,
                distanceMiles = 0.0,
                dollarsPerMile = 0.0,
                dollarsPerHour = 0.0,
                estimatedTimeMinutes = estTimeMinutes,
                handlingMinutes = handlingMinutes,
                nonShopLegs = nonShopLegs,
                pricedShopItemsPerMinute = economy.effectiveShopItemsPerMinute,
                pricedBasePickupMinutes = economy.effectiveBasePickupMinutes,
                itemCount = items,
                merchantName = merchants,
                isUsingDefaults = economy.isUsingDefaults,
                payKnown = payKnown,
            )
        }

        // --- 3c. No pay ⇒ NO VERDICT (#1733) ---
        // Every score input below is a net figure, so scoring an unread pay scored a $0 offer: a fabricated loss, a
        // negative $/hr and a DECLINE that the fold froze into history. Same shape and same precedence as 3b: the
        // pay-independent verdicts above still stand, and the pay-derived fields are already the 0.0 placeholders.
        // Distance, operating cost, time and handling stay as computed, because none of them reads pay.
        if (!payKnown) {
            return OfferEvaluation(
                action = OfferAction.NOTHING,
                score = 0.0,
                qualityLevel = OfferQuality.UNKNOWN,
                payAmount = grossPay,
                fuelCostEstimate = fuelCost,
                nonFuelCostEstimate = nonFuelCost,
                totalOperatingCost = operatingCost,
                operatingCostPerMile = economy.operatingCostPerMile,
                netPayAmount = netPay,
                distanceMiles = dist,
                dollarsPerMile = dpm,
                dollarsPerHour = activeHourly,
                estimatedTimeMinutes = estTimeMinutes,
                handlingMinutes = handlingMinutes,
                nonShopLegs = nonShopLegs,
                pricedShopItemsPerMinute = economy.effectiveShopItemsPerMinute,
                pricedBasePickupMinutes = economy.effectiveBasePickupMinutes,
                itemCount = items,
                merchantName = merchants,
                isUsingDefaults = economy.isUsingDefaults,
                payKnown = false,
            )
        }

        // MANUAL_REVIEW: flag for later action override
        val requiresManualReview = RuleHit.REVIEW_STORE in hits

        // SCORE_MODIFIER: collect all matching multipliers, fold into one
        val scoreModifier = activeMerchantRules
            .filter { rule ->
                rule.action == MerchantAction.SCORE_MODIFIER &&
                        rule.storeName.lowercase().trim() in offerStoreNames
            }
            .mapNotNull { it.scoreModifier }
            .fold(1.0f) { acc, mod -> acc * mod }

        // --- 4. Calculate Dynamic Weights (Rank Based, MetricRules only) ---
        val activeMetricRules = activeRules.filterIsInstance<ScoringRule.MetricRule>()
        val n = activeMetricRules.size
        val denominator = if (n > 0) (n * (n + 1)) / 2.0 else 1.0

        var totalWeightedScore = 0.0

        // --- 5. Iterate MetricRules ---
        activeMetricRules.forEachIndexed { index, rule ->
            val rankWeight = (n - index) / denominator
            val score = calculateMetricScore(rule, netPay, dpm, activeHourly, dist, items)
            totalWeightedScore += (score * rankWeight)
        }

        // --- 6. Apply Score Modifier ---
        val rawScore = (totalWeightedScore * 100).coerceIn(0.0, 100.0)
        val finalScore = (rawScore * scoreModifier).coerceIn(0.0, 100.0)

        // --- 7. Decision ---
        val action = when {
            requiresManualReview -> OfferAction.MANUAL_REVIEW
            finalScore >= ACCEPT_THRESHOLD -> OfferAction.ACCEPT
            finalScore <= DECLINE_THRESHOLD -> OfferAction.DECLINE
            else -> OfferAction.NOTHING
        }

        val quality = ScoringUtils.determineOfferQuality(finalScore)

        // --- 8. Caveat warnings for unrealistic rule targets ---
        val warnings = buildCaveatWarnings(activeMetricRules)

        return OfferEvaluation(
            action = action,
            score = finalScore,
            qualityLevel = quality,
            payAmount = grossPay,
            fuelCostEstimate = fuelCost,
            nonFuelCostEstimate = nonFuelCost,
            totalOperatingCost = operatingCost,
            operatingCostPerMile = economy.operatingCostPerMile,
            netPayAmount = netPay,
            distanceMiles = dist,
            dollarsPerMile = dpm,
            dollarsPerHour = activeHourly,
            estimatedTimeMinutes = estTimeMinutes,
            handlingMinutes = handlingMinutes,
            nonShopLegs = nonShopLegs,
            pricedShopItemsPerMinute = economy.effectiveShopItemsPerMinute,
            pricedBasePickupMinutes = economy.effectiveBasePickupMinutes,
            itemCount = items,
            merchantName = merchants,
            isUsingDefaults = economy.isUsingDefaults,
            warnings = warnings,
        )
    }

    private fun calculateMetricScore(
        rule: ScoringRule.MetricRule,
        netPay: Double,
        dpm: Double,
        hourly: Double,
        dist: Double,
        items: Double
    ): Double {
        val target = rule.targetValue.toDouble()
        if (target == 0.0) return 1.0 // Prevent divide by zero

        return when (rule.metricType) {
            // "Higher is Better" Metrics
            MetricType.PAYOUT -> (netPay / target).coerceIn(0.0, 1.0)
            MetricType.DOLLAR_PER_MILE -> (dpm / target).coerceIn(0.0, 1.0)
            MetricType.ACTIVE_HOURLY -> (hourly / target).coerceIn(0.0, 1.0)

            // "Lower is Better" Metrics (Limits)
            MetricType.MAX_DISTANCE -> {
                if (dist > target) 0.0 else 1.0 - (dist / target)
            }

            MetricType.ITEM_COUNT -> {
                if (items > target) 0.0 else 1.0 - (items / target)
            }
        }.coerceIn(0.0, 1.0)
    }

    /**
     * Caveats for rule targets above preset warning thresholds.
     *
     * P8 (#936): the copy names no platform and quotes no per-platform pay norms — this is the
     * platform-agnostic core, and "most DoorDash offers pay $0.80–$1.50/mi" was both a platform
     * literal in `:domain` and a market-specific claim we don't measure. The thresholds stay; the
     * wording describes the preset threshold and keeps recommendations distinct from taps.
     */
    private fun buildCaveatWarnings(rules: List<ScoringRule.MetricRule>): List<String> =
        rules.mapNotNull { rule ->
            val target = rule.targetValue.toDouble()
            val consequence =
                "A Decline recommendation doesn't tap anything in the delivery app."
            when (rule.metricType) {
                MetricType.DOLLAR_PER_MILE -> if (target > REALISTIC_MAX_DPM)
                    "Profit/mi target ${Formats.money(target)} is above the ${Formats.money(REALISTIC_MAX_DPM)} warning level. $consequence"
                else null

                MetricType.ACTIVE_HOURLY -> if (target > REALISTIC_MAX_HOURLY)
                    "Profit/hr target ${Formats.money(target)} is above the ${Formats.money(REALISTIC_MAX_HOURLY)} warning level. $consequence"
                else null

                MetricType.PAYOUT -> if (target > REALISTIC_MAX_PAYOUT)
                    "Minimum profit ${Formats.money(target)} is above the ${Formats.money(REALISTIC_MAX_PAYOUT)} warning level. $consequence"
                else null

                else -> null
            }
        }

    companion object {
        /** Score at or above which the verdict is ACCEPT. */
        const val ACCEPT_THRESHOLD = 70.0

        /** Score at or below which the verdict is DECLINE. */
        const val DECLINE_THRESHOLD = 30.0

        private const val REALISTIC_MAX_DPM = 2.00
        private const val REALISTIC_MAX_HOURLY = 35.00
        private const val REALISTIC_MAX_PAYOUT = 15.00
    }
}
