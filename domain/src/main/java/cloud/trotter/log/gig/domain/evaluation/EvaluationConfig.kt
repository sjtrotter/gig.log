package cloud.trotter.log.gig.domain.evaluation

import cloud.trotter.log.gig.domain.state.Platform

/**
 * The Snapshot of all rules and Dasher economy settings needed to score an offer.
 */
data class EvaluationConfig(
    val protectStatsMode: Boolean = false,
    val rules: List<ScoringRule> = emptyList(),
    /**
     * When `false`, the evaluator hard-declines any offer with a shop-for-items leg before scoring
     * ([OfferEvaluator]; #762 D12) — the driver has opted out of shopping (no Red Card / won't shop),
     * so the Settings "Allow Shopping Orders" toggle's promise is enforced at the verdict edge. Takes
     * precedence over [protectStatsMode] (a capability constraint beats the acceptance-rate goal).
     */
    val allowShopping: Boolean = true,
    /**
     * #588: **unresolved** shop-pace fields until [forPlatform] runs. [shopRates] is per-platform, so
     * a raw [EvaluationConfig] can't know which platform's learned pace/seed belongs in
     * [UserEconomy.learnedShopItemsPerMinute] / [UserEconomy.shopSeedItemsPerMin] — those fields on
     * THIS [userEconomy] are whatever the last [forPlatform] call (if any) stamped, which for a
     * freshly-constructed/raw config is the domain default seed, not any platform's real pace. A
     * consumer that scores an offer against the raw config (skipping [forPlatform]) silently gets
     * seed-only pricing. [OfferSimulation.simulate] explicitly resolves the generic platform.
     */
    val userEconomy: UserEconomy = UserEconomy(),
    /**
     * #588: the learned shopping pace **per platform** — an offer's own platform selects its entry at
     * eval time via [forPlatform]. A platform absent from the map has no learned pace yet and resolves
     * to its [ShopRateSeeds] seed. Keyed by [Platform] (never a global), so a DoorDash-learned pace can
     * never price an Instacart / Uber shop.
     */
    val shopRates: Map<Platform, LearnedShopRate> = emptyMap(),
    /**
     * #823 Phase 1: the learned **items:units ratio** per platform — the units→items-equivalent
     * factor an offer's own platform selects at eval time via [forPlatform]. Keyed by [Platform]
     * (never a global, P8), so a DoorDash-learned ratio can never convert an Uber shop's units. A
     * platform absent from the map has no learned ratio yet and resolves to its
     * [ItemsPerUnitRatioSeeds] seed.
     */
    val itemsPerUnitRatios: Map<Platform, LearnedItemsPerUnitRatio> = emptyMap(),
    val timeConstants: Map<Platform, LearnedTimeConstants> = emptyMap(),

) {
    /** The vehicle's travel profile: the time model every platform's learned constants blend towards. */
    val travelSeed: TimeConstantPair
        get() = userEconomy.vehicleInputs.travel.let { TimeConstantPair(it.minutesPerMile, it.basePickupMinutes) }

    /**
     * #588: resolve THIS offer's [platform]'s learned pace + seed into [userEconomy], producing the
     * config the evaluator scores against. Keeps [OfferEvaluator.evaluate] and
     * [UserEconomy.effectiveShopItemsPerMinute] signature-unchanged — the `learned*`/`seed` fields on
     * the returned economy mean "the resolved pair for this offer's platform", which is exactly what the
     * single evaluator consumer already reads. A platform with no samples yields its seed, never
     * another platform's learned rate (even one past the trust gate).
     *
     * **Contract:** call this before scoring ANY offer. Skipping it (evaluating against the raw
     * [userEconomy]) is not an error — it means learned fields are whatever they were on this
     * config already (seed-only for a freshly-built one), never a platform's real learned pace.
     */
    fun forPlatform(platform: Platform): EvaluationConfig {
        val learned = shopRates[platform]
        val learnedRatio = itemsPerUnitRatios[platform]
        val time = timeConstants[platform]
        val seed = travelSeed
        return copy(
            userEconomy = userEconomy.copy(
                learnedMinutesPerMile = time?.median?.minutesPerMile,
                learnedStopOverheadMinutes = time?.median?.stopOverheadMinutes,
                timeConstantSampleCount = time?.sampleCount ?: 0,
                avgMinutesPerMile = if (userEconomy.isUserSet(EconomyField.AVG_MIN_PER_MILE))
                    userEconomy.avgMinutesPerMile else seed.minutesPerMile,
                basePickupMinutes = if (userEconomy.isUserSet(EconomyField.BASE_PICKUP_MIN))
                    userEconomy.basePickupMinutes else seed.stopOverheadMinutes,
                learnedShopItemsPerMinute = learned?.itemsPerMin,
                shopRateSampleCount = learned?.sampleCount ?: 0,
                shopSeedItemsPerMin = ShopRateSeeds.seedFor(platform),
                // #823 Phase 1: resolve THIS platform's items:units ratio (learned + seed) into the
                // economy, symmetric to the shop-pace resolution above. A platform with no samples
                // yields its seed, never another platform's learned ratio.
                learnedItemsPerUnitRatio = learnedRatio?.ratio,
                itemsPerUnitRatioSampleCount = learnedRatio?.sampleCount ?: 0,
                itemsPerUnitRatioSeed = ItemsPerUnitRatioSeeds.seedFor(platform),
            ),
        )
    }
}
