package cloud.trotter.log.gig.domain.evaluation

import org.junit.Assert.assertNull

import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import cloud.trotter.log.gig.domain.model.vehicle.Bicycle
import cloud.trotter.log.gig.domain.model.vehicle.ElectricCar
import cloud.trotter.log.gig.domain.model.vehicle.FixedCosts
import cloud.trotter.log.gig.domain.model.vehicle.GasCar
import cloud.trotter.log.gig.domain.model.vehicle.GasCarClass
import cloud.trotter.log.gig.domain.model.vehicle.VehiclePresets
import cloud.trotter.log.gig.domain.model.vehicle.WearProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OfferEvaluatorTest {

    @Test
    fun `incremental figures preserve preference verdicts without derived metrics`() {
        val parsed = offer(pay = 10.5, dist = 1.5, itemCount = 127, orderType = OrderType.SHOP_FOR_ITEMS)
            .copy(quoteBasis = OfferQuoteBasis.INCREMENTAL, timeToCompleteMinutes = 1L)
        val cases = listOf(
            Triple(defaultConfig, OfferAction.NOTHING, OfferQuality.UNKNOWN),
            Triple(config(blockRule("Test Store")), OfferAction.DECLINE, OfferQuality.BLOCKED),
            Triple(defaultConfig.copy(allowShopping = false), OfferAction.DECLINE, OfferQuality.SHOP_DECLINED),
            Triple(config(blockRule("Test Store")).copy(protectStatsMode = true), OfferAction.ACCEPT, OfferQuality.PROTECTED),
            Triple(
                config(blockRule("Test Store")).copy(allowShopping = false, protectStatsMode = true),
                OfferAction.DECLINE, OfferQuality.SHOP_DECLINED,
            ),
        )
        for ((cfg, action, quality) in cases) {
            val result = evaluator.evaluate(parsed, cfg)
            assertEquals(action, result.action)
            assertEquals(quality, result.qualityLevel)
            assertEquals(if (action == OfferAction.ACCEPT) 100.0 else 0.0, result.score, 0.0)
            assertEquals(OfferQuoteBasis.INCREMENTAL, result.quoteBasis)
            assertEquals(0.0, result.fuelCostEstimate, 0.0)
            assertEquals(0.0, result.nonFuelCostEstimate, 0.0)
            assertEquals(0.0, result.totalOperatingCost, 0.0)
            assertEquals(10.5, result.netPayAmount, 0.0)
            assertEquals(0.0, result.dollarsPerMile, 0.0)
            assertEquals(0.0, result.dollarsPerHour, 0.0)
            assertEquals(0.0, result.estimatedTimeMinutes, 0.0)
            assertFalse(result.hasDistanceMetrics)
            assertEquals(10.5, result.payAmount, 0.0)
            assertEquals(1.5, result.distanceMiles, 0.0)
            assertEquals(127.0, result.itemCount, 0.0)
            assertEquals(1L, result.incrementalMinutes)
            assertNull(result.handlingMinutes)
            assertNull(result.pricedShopItemsPerMinute)
            assertNull(result.pricedBasePickupMinutes)
        }
    }

    private lateinit var evaluator: OfferEvaluator

    /**
     * Zero-cost economy used by all metric scoring tests so they can assert exact values
     * without fuel cost skewing the numbers. Fuel cost behavior has its own test section.
     */
    private val noCostEconomy = TestEconomies.costFree()

    // Default config: single PAYOUT rule, target $7.00, no fuel cost
    private val defaultConfig = EvaluationConfig(
        rules = listOf(
            ScoringRule.MetricRule(
                id = "payout",
                metricType = MetricType.PAYOUT,
                targetValue = 7.0f
            )
        ),
        userEconomy = noCostEconomy,
    )

    @Before
    fun setup() {
        evaluator = OfferEvaluator()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun offer(
        pay: Double? = 7.0,
        dist: Double? = 3.0,
        itemCount: Int = 1,
        storeName: String = "Test Store",
        orderType: OrderType = OrderType.PICKUP,
    ) = ParsedOffer(
        offerHash = "test-hash",
        payAmount = pay,
        distanceMiles = dist,
        itemCount = itemCount,
        orders = listOf(
            ParsedOrder(
                orderIndex = 0,
                orderType = orderType,
                storeName = storeName,
                itemCount = itemCount,
                isItemCountEstimated = false,
                badges = emptySet()
            )
        )
    )

    private fun metricRule(metric: MetricType, target: Float, enabled: Boolean = true) =
        ScoringRule.MetricRule(id = metric.name, metricType = metric, targetValue = target, isEnabled = enabled)

    private fun blockRule(storeName: String) =
        ScoringRule.MerchantRule(id = "block_$storeName", storeName = storeName, action = MerchantAction.BLOCK)

    private fun reviewRule(storeName: String) =
        ScoringRule.MerchantRule(id = "review_$storeName", storeName = storeName, action = MerchantAction.MANUAL_REVIEW)

    private fun modifierRule(storeName: String, modifier: Float) =
        ScoringRule.MerchantRule(id = "mod_$storeName", storeName = storeName, action = MerchantAction.SCORE_MODIFIER, scoreModifier = modifier)

    private fun config(vararg rules: ScoringRule) =
        EvaluationConfig(rules = rules.toList(), userEconomy = noCostEconomy)

    /**
     * Builds a [UserEconomy] where only fuel cost is non-zero. Used by fuel-cost
     * tests to isolate fuel behavior from the rest of the operating-cost model.
     */
    private fun fuelOnlyEconomy(vehicleMpg: Double, gasPricePerGallon: Double) =
        TestEconomies.fuelOnly(vehicleMpg, gasPricePerGallon)

    // -------------------------------------------------------------------------
    // Protect Stats Mode
    // -------------------------------------------------------------------------

    @Test
    fun `protectStatsMode - always returns ACCEPT with score 100`() {
        val cfg = EvaluationConfig(protectStatsMode = true, rules = emptyList(), userEconomy = noCostEconomy)
        val result = evaluator.evaluate(offer(pay = 1.0), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
        assertEquals(100.0, result.score, 0.0001)
        assertEquals(OfferQuality.PROTECTED, result.qualityLevel)
    }

    @Test
    fun `protectStatsMode - overrides even a very bad offer`() {
        val cfg = EvaluationConfig(protectStatsMode = true, rules = emptyList(), userEconomy = noCostEconomy)
        val result = evaluator.evaluate(offer(pay = 0.01, dist = 100.0), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    // -------------------------------------------------------------------------
    // Allow Shopping toggle (#762 D12)
    // -------------------------------------------------------------------------

    @Test
    fun `allowShopping off - shop offer hard-declines before scoring`() {
        val cfg = EvaluationConfig(
            allowShopping = false,
            rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)),
            userEconomy = noCostEconomy,
        )
        // A generous shop offer that would otherwise ACCEPT.
        val result = evaluator.evaluate(offer(pay = 30.0, orderType = OrderType.SHOP_FOR_ITEMS), cfg)
        assertEquals(OfferAction.DECLINE, result.action)
        assertEquals(0.0, result.score, 0.0001)
        assertEquals(OfferQuality.SHOP_DECLINED, result.qualityLevel)
    }

    @Test
    fun `allowShopping off - non-shop offer is unaffected`() {
        val cfg = EvaluationConfig(
            allowShopping = false,
            rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)),
            userEconomy = noCostEconomy,
        )
        val result = evaluator.evaluate(offer(pay = 10.0, orderType = OrderType.PICKUP), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `allowShopping on (default) - shop offer scores normally`() {
        // allowShopping defaults to true; a shop offer flows through metric scoring.
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f))
        val result = evaluator.evaluate(offer(pay = 10.0, orderType = OrderType.SHOP_FOR_ITEMS), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `allowShopping off - overrides protectStatsMode for a shop offer`() {
        // Capability constraint beats the acceptance-rate goal: even in protect-stats mode, a shop
        // offer is declined when shopping is off.
        val cfg = EvaluationConfig(
            protectStatsMode = true,
            allowShopping = false,
            rules = emptyList(),
            userEconomy = noCostEconomy,
        )
        val result = evaluator.evaluate(offer(pay = 10.0, orderType = OrderType.SHOP_FOR_ITEMS), cfg)
        assertEquals(OfferAction.DECLINE, result.action)
        assertEquals(OfferQuality.SHOP_DECLINED, result.qualityLevel)
    }

    @Test
    fun `allowShopping off - protectStatsMode still accepts a non-shop offer`() {
        val cfg = EvaluationConfig(
            protectStatsMode = true,
            allowShopping = false,
            rules = emptyList(),
            userEconomy = noCostEconomy,
        )
        val result = evaluator.evaluate(offer(pay = 1.0, orderType = OrderType.PICKUP), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
        assertEquals(OfferQuality.PROTECTED, result.qualityLevel)
    }

    // -------------------------------------------------------------------------
    // Empty / Disabled Rules
    // -------------------------------------------------------------------------

    @Test
    fun `no active rules - returns NOTHING with score 0`() {
        val cfg = EvaluationConfig(rules = emptyList(), userEconomy = noCostEconomy)
        val result = evaluator.evaluate(offer(), cfg)
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(0.0, result.score, 0.0001)
    }

    @Test
    fun `all rules disabled - returns NOTHING with score 0`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f, enabled = false))
        val result = evaluator.evaluate(offer(), cfg)
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(0.0, result.score, 0.0001)
    }

    // -------------------------------------------------------------------------
    // PAYOUT metric
    // -------------------------------------------------------------------------

    @Test
    fun `payout at target - scores full weight, returns ACCEPT`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f))
        val result = evaluator.evaluate(offer(pay = 7.0), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
        assertEquals(100.0, result.score, 0.0001)
    }

    @Test
    fun `payout below target - partial score`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f))
        val result = evaluator.evaluate(offer(pay = 5.0), cfg)
        // score = (5/10) * 100 = 50.0 → NOTHING
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(50.0, result.score, 0.0001)
    }

    @Test
    fun `payout zero - scores 0, returns DECLINE`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f))
        val result = evaluator.evaluate(offer(pay = 0.0), cfg)
        assertEquals(OfferAction.DECLINE, result.action)
        assertEquals(0.0, result.score, 0.0001)
    }

    @Test
    fun `payout above target - clamps to 100`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f))
        val result = evaluator.evaluate(offer(pay = 100.0), cfg)
        assertEquals(100.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    // -------------------------------------------------------------------------
    // DOLLAR_PER_MILE metric
    // -------------------------------------------------------------------------

    @Test
    fun `dollar per mile at target - full score`() {
        val cfg = config(metricRule(MetricType.DOLLAR_PER_MILE, 2.0f))
        val result = evaluator.evaluate(offer(pay = 6.0, dist = 3.0), cfg) // $2/mi net (no fuel cost)
        assertEquals(100.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `dollar per mile below target - partial score`() {
        val cfg = config(metricRule(MetricType.DOLLAR_PER_MILE, 2.0f))
        val result = evaluator.evaluate(offer(pay = 3.0, dist = 3.0), cfg) // $1/mi net
        assertEquals(50.0, result.score, 0.0001)
        assertEquals(OfferAction.NOTHING, result.action)
    }

    // -------------------------------------------------------------------------
    // MAX_DISTANCE metric (lower is better)
    // -------------------------------------------------------------------------

    @Test
    fun `max distance - within limit scores above 0`() {
        val cfg = config(metricRule(MetricType.MAX_DISTANCE, 10.0f))
        // dist=5, target=10 → score = (1 - 5/10) * 100 = 50 → NOTHING
        val result = evaluator.evaluate(offer(dist = 5.0), cfg)
        assertTrue(result.score > 0.0)
        assertEquals(OfferAction.NOTHING, result.action)
    }

    @Test
    fun `max distance - well within limit scores ACCEPT`() {
        val cfg = config(metricRule(MetricType.MAX_DISTANCE, 10.0f))
        // dist=2, target=10 → score = (1 - 2/10) * 100 = 80 → ACCEPT
        val result = evaluator.evaluate(offer(dist = 2.0), cfg)
        assertEquals(80.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `max distance - exceeds limit scores 0`() {
        val cfg = config(metricRule(MetricType.MAX_DISTANCE, 5.0f))
        val result = evaluator.evaluate(offer(dist = 10.0), cfg)
        assertEquals(0.0, result.score, 0.0001)
        assertEquals(OfferAction.DECLINE, result.action)
    }

    @Test
    fun `max distance - exactly at limit scores 0`() {
        // dist == target → 1.0 - (dist/target) = 0.0
        val cfg = config(metricRule(MetricType.MAX_DISTANCE, 5.0f))
        val result = evaluator.evaluate(offer(dist = 5.0), cfg)
        assertEquals(0.0, result.score, 0.0001)
    }

    // -------------------------------------------------------------------------
    // ITEM_COUNT metric (lower is better)
    // -------------------------------------------------------------------------

    @Test
    fun `item count - within limit scores above 0`() {
        val cfg = config(metricRule(MetricType.ITEM_COUNT, 10.0f))
        val result = evaluator.evaluate(offer(itemCount = 3), cfg)
        assertTrue(result.score > 0.0)
    }

    @Test
    fun `item count - exceeds limit scores 0, returns DECLINE`() {
        val cfg = config(metricRule(MetricType.ITEM_COUNT, 5.0f))
        val result = evaluator.evaluate(offer(itemCount = 10), cfg)
        assertEquals(0.0, result.score, 0.0001)
        assertEquals(OfferAction.DECLINE, result.action)
    }

    // -------------------------------------------------------------------------
    // ACTIVE_HOURLY metric
    // -------------------------------------------------------------------------

    @Test
    fun `active hourly at target - full score`() {
        // 3 miles * 2.5 min/mi + 7 = 14.5 min = 14.5/60 hrs (default constants)
        // No fuel cost (E_BIKE) → netPay = pay
        val estTimeHours = ((3.0 * UserEconomy.DEFAULT_MINUTES_PER_MILE) + UserEconomy.DEFAULT_BASE_PICKUP_MINUTES) / 60.0
        val targetHourly = 20.0
        val pay = targetHourly * estTimeHours
        val cfg = config(metricRule(MetricType.ACTIVE_HOURLY, targetHourly.toFloat()))
        val result = evaluator.evaluate(offer(pay = pay, dist = 3.0), cfg)
        assertEquals(100.0, result.score, 0.5)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    // -------------------------------------------------------------------------
    // Multi-rule weighted scoring
    // -------------------------------------------------------------------------

    @Test
    fun `multi-rule - higher ranked rule has more weight`() {
        // Rule 1 (rank 1, highest weight): PAYOUT target $10 → offer pays $10 → score 1.0
        // Rule 2 (rank 2, lower weight):   MAX_DISTANCE target 5mi → offer is 10mi → score 0.0
        // With 2 rules: weights are 2/3 and 1/3
        // Expected final = (1.0 * 2/3 + 0.0 * 1/3) * 100 = 66.67 → NOTHING (not ACCEPT)
        val cfg = config(
            metricRule(MetricType.PAYOUT, 10.0f),
            metricRule(MetricType.MAX_DISTANCE, 5.0f),
        )
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 10.0), cfg)
        assertEquals(66.67, result.score, 0.5)
        assertEquals(OfferAction.NOTHING, result.action)
    }

    @Test
    fun `multi-rule - all rules pass returns ACCEPT`() {
        val cfg = config(
            metricRule(MetricType.PAYOUT, 7.0f),
            metricRule(MetricType.DOLLAR_PER_MILE, 1.5f),
        )
        // $10 / 3mi = $3.33/mi — well above both targets
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 3.0), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
        assertTrue(result.score >= 70.0)
    }

    // -------------------------------------------------------------------------
    // Output fields
    // -------------------------------------------------------------------------

    @Test
    fun `evaluation output - computed fields are correct`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f))
        val result = evaluator.evaluate(offer(pay = 7.0, dist = 3.0, storeName = "Taco Bell"), cfg)
        assertEquals(7.0, result.payAmount, 0.0001)
        assertEquals(0.0, result.fuelCostEstimate, 0.0001) // E_BIKE
        assertEquals(7.0, result.netPayAmount, 0.0001)
        assertEquals(3.0, result.distanceMiles, 0.0001)
        assertEquals(7.0 / 3.0, result.dollarsPerMile, 0.01)
        assertEquals("Taco Bell", result.merchantName)
        // 3 miles * 2.5 min/mi + 7 base = 14.5 min
        assertEquals(14.5, result.estimatedTimeMinutes, 0.0001)
    }

    @Test
    fun `evaluation output - estimatedTimeMinutes uses UserEconomy constants`() {
        val economy = noCostEconomy.copy(avgMinutesPerMile = 4.0, basePickupMinutes = 10.0)
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)), userEconomy = economy)
        // 5 miles * 4 min/mi + 10 = 30 min
        val result = evaluator.evaluate(offer(pay = 7.0, dist = 5.0), cfg)
        assertEquals(30.0, result.estimatedTimeMinutes, 0.0001)
    }

    @Test
    fun `evaluation output - multi-store offer joins names`() {
        val offer = ParsedOffer(
            offerHash = "multi",
            payAmount = 10.0,
            distanceMiles = 4.0,
            orders = listOf(
                ParsedOrder(0, OrderType.PICKUP, "Taco Bell", 1, false, emptySet()),
                ParsedOrder(1, OrderType.PICKUP, "Pizza Hut", 1, false, emptySet()),
            )
        )
        val result = evaluator.evaluate(offer, defaultConfig)
        assertEquals("Taco Bell & Pizza Hut", result.merchantName)
    }

    @Test
    fun `evaluation output - duplicate store names deduplicated`() {
        val offer = ParsedOffer(
            offerHash = "same-store",
            payAmount = 10.0,
            distanceMiles = 4.0,
            orders = listOf(
                ParsedOrder(0, OrderType.PICKUP, "McDonald's", 1, false, emptySet()),
                ParsedOrder(1, OrderType.PICKUP, "McDonald's", 1, false, emptySet()),
            )
        )
        val result = evaluator.evaluate(offer, defaultConfig)
        assertEquals("McDonald's", result.merchantName)
    }

    @Test
    fun `evaluation output - no orders shows Unknown Store`() {
        val offer = ParsedOffer(offerHash = "no-orders", payAmount = 7.0, distanceMiles = 3.0)
        val result = evaluator.evaluate(offer, defaultConfig)
        assertEquals("Unknown Store", result.merchantName)
    }

    // -------------------------------------------------------------------------
    // Action thresholds
    // -------------------------------------------------------------------------

    @Test
    fun `action threshold - score exactly 70 returns ACCEPT`() {
        // With 1 PAYOUT rule target=$10, pay=$7 → score = (7/10)*100 = 70.0
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f))
        val result = evaluator.evaluate(offer(pay = 7.0), cfg)
        assertEquals(70.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `action threshold - score exactly 30 returns DECLINE`() {
        // With 1 PAYOUT rule target=$10, pay=$3 → score = (3/10)*100 = 30.0
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f))
        val result = evaluator.evaluate(offer(pay = 3.0), cfg)
        assertEquals(30.0, result.score, 0.0001)
        assertEquals(OfferAction.DECLINE, result.action)
    }

    @Test
    fun `action threshold - score between 30 and 70 returns NOTHING`() {
        // pay=$5, target=$10 → score = 50
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f))
        val result = evaluator.evaluate(offer(pay = 5.0), cfg)
        assertEquals(50.0, result.score, 0.0001)
        assertEquals(OfferAction.NOTHING, result.action)
    }

    // -------------------------------------------------------------------------
    // Target value edge cases
    // -------------------------------------------------------------------------

    @Test
    fun `target value zero - returns full score to prevent divide-by-zero`() {
        val cfg = EvaluationConfig(
            rules = listOf(ScoringRule.MetricRule(id = "zero", metricType = MetricType.PAYOUT, targetValue = 0.0f)),
            userEconomy = noCostEconomy,
        )
        val result = evaluator.evaluate(offer(pay = 5.0), cfg)
        assertEquals(100.0, result.score, 0.0001)
    }

    // -------------------------------------------------------------------------
    // Unparsed distance ⇒ NO VERDICT (#936)
    //
    // The predecessor of this section pinned the bug: `distance null defaults to 1 - prevents
    // divide-by-zero in dpm` asserted score 100 (a full ACCEPT) for a $2.00 offer of unknown
    // length, because `?: 1.0` fabricated a one-mile trip. Distance is the denominator of every
    // cost and rate metric, so the fail-SAFE direction is no verdict at all.
    // -------------------------------------------------------------------------

    @Test
    fun `null distance - is NOT scored as a 1-mile trip (the #936 regression)`() {
        val cfg = config(metricRule(MetricType.DOLLAR_PER_MILE, 2.0f))
        val result = evaluator.evaluate(offer(pay = 2.0, dist = null), cfg)
        // Was: dist ?: 1.0 → dpm = 2.0/1.0 = 2.0 → score 100 → ACCEPT.
        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(0.0, result.score, 0.0001)
    }

    @Test
    fun `null distance - fabricates no per-mile, per-hour or cost figure`() {
        // A real (costly) economy: if any distance-derived field were computed off a fabricated
        // mile, these would be non-zero.
        val cfg = EvaluationConfig(
            rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)),
            userEconomy = fuelOnlyEconomy(vehicleMpg = 20.0, gasPricePerGallon = 4.0),
        )
        val result = evaluator.evaluate(offer(pay = 12.5, dist = null), cfg)

        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertEquals(0.0, result.distanceMiles, 0.0)
        assertEquals(0.0, result.dollarsPerMile, 0.0)
        assertEquals(0.0, result.dollarsPerHour, 0.0)
        assertEquals(0.0, result.fuelCostEstimate, 0.0)
        assertEquals(0.0, result.nonFuelCostEstimate, 0.0)
        assertEquals(0.0, result.totalOperatingCost, 0.0)
        // Gross pay is real (it parsed); net is gross because NO cost was deducted — an unknown
        // cost, not a fabricated one-mile cost.
        assertEquals(12.5, result.payAmount, 0.0001)
        assertEquals(12.5, result.netPayAmount, 0.0001)
        // The economy's own per-mile rate is NOT distance-derived and stays real — the analytics
        // projector freezes it as the session cost-per-mile.
        assertEquals(cfg.userEconomy.operatingCostPerMile, result.operatingCostPerMile, 1e-9)
        // The consumer-facing contract: renderers must treat those zeros as "unknown".
        assertFalse(result.hasDistanceMetrics)
    }

    @Test
    fun `zero distance - is unscoreable for the same reason as a null one`() {
        val cfg = config(metricRule(MetricType.DOLLAR_PER_MILE, 2.0f))
        val result = evaluator.evaluate(offer(pay = 2.0, dist = 0.0), cfg)
        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertFalse(result.hasDistanceMetrics)
    }

    @Test
    fun `null distance - a MAX_DISTANCE rule cannot score it as within the limit`() {
        // The sharpest fail-open shape: `1.0 - (dist / target)` gave a fabricated mile nearly full
        // marks on a distance limit it was never measured against.
        val cfg = config(metricRule(MetricType.MAX_DISTANCE, 10.0f))
        val result = evaluator.evaluate(offer(pay = 20.0, dist = null), cfg)
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(0.0, result.score, 0.0001)
    }

    @Test
    fun `null distance - the shopping opt-out still hard-declines first`() {
        // #762 D12's promise ("if off, Red Card orders are auto-declined") is a capability
        // constraint, not an economic verdict — it must stay true even with no distance.
        val cfg = EvaluationConfig(
            rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)),
            userEconomy = noCostEconomy,
            allowShopping = false,
        )
        val result = evaluator.evaluate(
            offer(pay = 20.0, dist = null, orderType = OrderType.SHOP_FOR_ITEMS), cfg,
        )
        assertEquals(OfferAction.DECLINE, result.action)
        assertEquals(OfferQuality.SHOP_DECLINED, result.qualityLevel)
        // …but it still invents no mileage economics.
        assertEquals(0.0, result.distanceMiles, 0.0)
        assertEquals(0.0, result.dollarsPerHour, 0.0)
    }

    @Test
    fun `null distance - a BLOCK-listed merchant still hard-declines first`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f), blockRule("Taco Bell"))
        val result = evaluator.evaluate(offer(pay = 20.0, dist = null, storeName = "Taco Bell"), cfg)
        assertEquals(OfferAction.DECLINE, result.action)
        assertEquals(OfferQuality.BLOCKED, result.qualityLevel)
    }

    @Test
    fun `fully-populated offer - evaluation is unchanged by the #936 guard`() {
        // Regression pin: the normal path must be byte-identical to pre-#936 behavior.
        val cfg = EvaluationConfig(
            rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)),
            userEconomy = fuelOnlyEconomy(vehicleMpg = 25.0, gasPricePerGallon = 3.0),
        )
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 5.0), cfg)
        val fuel = 5.0 * (3.0 / 25.0)

        assertTrue(result.hasDistanceMetrics)
        assertEquals(5.0, result.distanceMiles, 0.0)
        assertEquals(10.0, result.payAmount, 0.0001)
        assertEquals(fuel, result.fuelCostEstimate, 1e-9)
        assertEquals(10.0 - fuel, result.netPayAmount, 1e-9)
        assertEquals((10.0 - fuel) / 5.0, result.dollarsPerMile, 1e-9)
        assertEquals(100.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
        // $/hr is the real route rate (drive + handling), not a gated zero.
        assertEquals(
            (10.0 - fuel) / (result.estimatedTimeMinutes / 60.0),
            result.dollarsPerHour,
            1e-9,
        )
    }

    // -------------------------------------------------------------------------
    // MerchantRule - BLOCK
    // -------------------------------------------------------------------------

    @Test
    fun `BLOCK rule - matching store short-circuits to DECLINE with score 0`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f), blockRule("Taco Bell"))
        val result = evaluator.evaluate(offer(pay = 20.0, storeName = "Taco Bell"), cfg)
        assertEquals(OfferAction.DECLINE, result.action)
        assertEquals(0.0, result.score, 0.0001)
        assertEquals(OfferQuality.BLOCKED, result.qualityLevel)
    }

    @Test
    fun `BLOCK rule - matching is case-insensitive`() {
        val cfg = config(blockRule("taco bell"))
        val result = evaluator.evaluate(offer(storeName = "Taco Bell"), cfg)
        assertEquals(OfferAction.DECLINE, result.action)
    }

    @Test
    fun `BLOCK rule - non-matching store passes through to metric scoring`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f), blockRule("Taco Bell"))
        val result = evaluator.evaluate(offer(pay = 10.0, storeName = "Pizza Hut"), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `BLOCK rule - overrides protectStatsMode is not applicable (protectStats checked first)`() {
        // protectStatsMode returns ACCEPT before merchant rules are evaluated
        val cfg = EvaluationConfig(protectStatsMode = true, rules = listOf(blockRule("Taco Bell")), userEconomy = noCostEconomy)
        val result = evaluator.evaluate(offer(storeName = "Taco Bell"), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    // -------------------------------------------------------------------------
    // MerchantRule - MANUAL_REVIEW
    // -------------------------------------------------------------------------

    @Test
    fun `MANUAL_REVIEW rule - matching store overrides action regardless of score`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f), reviewRule("Chipotle"))
        // pay=10 → score=100, but MANUAL_REVIEW overrides to MANUAL_REVIEW action
        val result = evaluator.evaluate(offer(pay = 10.0, storeName = "Chipotle"), cfg)
        assertEquals(OfferAction.MANUAL_REVIEW, result.action)
    }

    @Test
    fun `MANUAL_REVIEW rule - non-matching store does not override action`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f), reviewRule("Chipotle"))
        val result = evaluator.evaluate(offer(pay = 10.0, storeName = "Pizza Hut"), cfg)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `MANUAL_REVIEW rule - score is still computed normally`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f), reviewRule("Chipotle"))
        // pay=5, target=10 → score=50
        val result = evaluator.evaluate(offer(pay = 5.0, storeName = "Chipotle"), cfg)
        assertEquals(OfferAction.MANUAL_REVIEW, result.action)
        assertEquals(50.0, result.score, 0.0001)
    }

    // -------------------------------------------------------------------------
    // MerchantRule - SCORE_MODIFIER
    // -------------------------------------------------------------------------

    @Test
    fun `SCORE_MODIFIER - positive boost raises score`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f), modifierRule("Chipotle", 1.5f))
        // pay=5, target=10 → raw score=50, * 1.5 = 75 → ACCEPT
        val result = evaluator.evaluate(offer(pay = 5.0, storeName = "Chipotle"), cfg)
        assertEquals(75.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `SCORE_MODIFIER - penalty reduces score`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f), modifierRule("Chipotle", 0.5f))
        // pay=7, target=7 → raw score=100, * 0.5 = 50 → NOTHING
        val result = evaluator.evaluate(offer(pay = 7.0, storeName = "Chipotle"), cfg)
        assertEquals(50.0, result.score, 0.0001)
        assertEquals(OfferAction.NOTHING, result.action)
    }

    @Test
    fun `SCORE_MODIFIER - score clamped to 100 on extreme boost`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 7.0f), modifierRule("Chipotle", 10.0f))
        val result = evaluator.evaluate(offer(pay = 7.0, storeName = "Chipotle"), cfg)
        assertEquals(100.0, result.score, 0.0001)
    }

    @Test
    fun `SCORE_MODIFIER - non-matching store modifier is not applied`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f), modifierRule("Chipotle", 0.1f))
        // pay=7, target=10 → raw score=70; modifier does NOT apply (wrong store)
        val result = evaluator.evaluate(offer(pay = 7.0, storeName = "Pizza Hut"), cfg)
        assertEquals(70.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `SCORE_MODIFIER - multiple matching modifiers are multiplied together`() {
        val cfg = config(
            metricRule(MetricType.PAYOUT, 10.0f),
            modifierRule("Chipotle", 2.0f),
            modifierRule("Chipotle", 0.5f), // 2.0 * 0.5 = 1.0 → no net change
        )
        val result = evaluator.evaluate(offer(pay = 5.0, storeName = "Chipotle"), cfg)
        assertEquals(50.0, result.score, 0.0001)
    }

    // -------------------------------------------------------------------------
    // MerchantRule - Merchant rules do not contribute to rank-based weights
    // -------------------------------------------------------------------------

    @Test
    fun `merchant rules do not skew rank-based metric weights`() {
        // With 1 metric rule (PAYOUT, target=$10) and 1 BLOCK rule for a different store,
        // the metric weight should still be 1.0 (sole metric rule gets full weight).
        val cfg = config(metricRule(MetricType.PAYOUT, 10.0f), blockRule("Taco Bell"))
        // Pizza Hut offer: not blocked, pay=7 → score = (7/10)*100 = 70 → ACCEPT
        val result = evaluator.evaluate(offer(pay = 7.0, storeName = "Pizza Hut"), cfg)
        assertEquals(70.0, result.score, 0.0001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    // -------------------------------------------------------------------------
    // Fuel cost (UserEconomy / #78)
    // -------------------------------------------------------------------------

    @Test
    fun `fuel cost - CAR economy deducts cost from net pay`() {
        // $3.50/gal, 35 mpg → $0.10/mi; 5 miles → $0.50 fuel cost
        val carEconomy = fuelOnlyEconomy(vehicleMpg = 35.0, gasPricePerGallon = 3.50)
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = carEconomy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 5.0), cfg)
        assertEquals(0.50, result.fuelCostEstimate, 0.001)
        assertEquals(9.50, result.netPayAmount, 0.001)
        assertEquals(10.0, result.payAmount, 0.001)
    }

    @Test
    fun `fuel cost - E_BIKE has zero fuel cost`() {
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)), userEconomy = noCostEconomy)
        val result = evaluator.evaluate(offer(pay = 7.0, dist = 10.0), cfg)
        assertEquals(0.0, result.fuelCostEstimate, 0.0001)
        assertEquals(7.0, result.netPayAmount, 0.0001)
    }

    @Test
    fun `fuel cost - metric scoring uses net pay not gross pay`() {
        // $4.00/gal, 20 mpg → $0.20/mi; 5 miles → $1.00 fuel cost
        // grossPay=$8, netPay=$7, target=$7 → PAYOUT score = 7/7 = 100
        val carEconomy = fuelOnlyEconomy(vehicleMpg = 20.0, gasPricePerGallon = 4.00)
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 7.0f)), userEconomy = carEconomy)
        val result = evaluator.evaluate(offer(pay = 8.0, dist = 5.0), cfg)
        assertEquals(1.0, result.fuelCostEstimate, 0.001)
        assertEquals(7.0, result.netPayAmount, 0.001)
        assertEquals(100.0, result.score, 0.001)
        assertEquals(OfferAction.ACCEPT, result.action)
    }

    @Test
    fun `fuel cost - high fuel cost can push net pay negative, scores 0`() {
        // $6.00/gal, 10 mpg → $0.60/mi; 10 miles → $6 fuel cost; grossPay=$5 → netPay=-$1
        val expensiveEconomy = fuelOnlyEconomy(vehicleMpg = 10.0, gasPricePerGallon = 6.00)
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 5.0f)), userEconomy = expensiveEconomy)
        val result = evaluator.evaluate(offer(pay = 5.0, dist = 10.0), cfg)
        assertEquals(0.0, result.score, 0.001)
        assertEquals(OfferAction.DECLINE, result.action)
    }

    // -------------------------------------------------------------------------
    // Time estimate constants (UserEconomy / #81)
    // -------------------------------------------------------------------------

    @Test
    fun `time estimate - custom minutesPerMile affects hourly calculation`() {
        // Rural market: slower pace, 5 min/mile instead of default 2.5
        val ruralEconomy = noCostEconomy.copy( // no running cost so we isolate time
            avgMinutesPerMile = 5.0,
            basePickupMinutes = 7.0,
        )
        // 3 miles * 5 min/mi + 7 = 22 min = 22/60 hrs
        val estTimeHours = (3.0 * 5.0 + 7.0) / 60.0
        val targetHourly = 20.0
        val pay = targetHourly * estTimeHours // pay that exactly hits target at rural pace
        val cfg = EvaluationConfig(
            rules = listOf(metricRule(MetricType.ACTIVE_HOURLY, targetHourly.toFloat())),
            userEconomy = ruralEconomy,
        )
        val result = evaluator.evaluate(offer(pay = pay, dist = 3.0), cfg)
        assertEquals(100.0, result.score, 0.5)
    }

    @Test
    fun `time estimate - custom basePickupMinutes affects hourly calculation`() {
        // Long-wait market: 15 min base overhead
        val slowPickupEconomy = noCostEconomy.copy(
            avgMinutesPerMile = UserEconomy.DEFAULT_MINUTES_PER_MILE,
            basePickupMinutes = 15.0,
        )
        val estTimeHours = (3.0 * UserEconomy.DEFAULT_MINUTES_PER_MILE + 15.0) / 60.0
        val targetHourly = 20.0
        val pay = targetHourly * estTimeHours
        val cfg = EvaluationConfig(
            rules = listOf(metricRule(MetricType.ACTIVE_HOURLY, targetHourly.toFloat())),
            userEconomy = slowPickupEconomy,
        )
        val result = evaluator.evaluate(offer(pay = pay, dist = 3.0), cfg)
        assertEquals(100.0, result.score, 0.5)
    }

    @Test
    fun `time estimate - two non-shop orders carry two base overheads (#1113)`() {
        val economy = noCostEconomy.copy(basePickupMinutes = 10.0)
        val cfg = defaultConfig.copy(userEconomy = economy)
        val stacked = offer(pay = 15.0, dist = 4.0).copy(
            orders = listOf(
                ParsedOrder(0, OrderType.PICKUP, "Taco Bell", 1, false, emptySet()),
                ParsedOrder(1, OrderType.PICKUP, "Pizza Hut", 1, false, emptySet()),
            ),
        )

        val result = evaluator.evaluate(stacked, cfg)

        assertEquals(2 * economy.basePickupMinutes, result.handlingMinutes!!, 0.0001)
        // 4 miles * 2.5 min/mi + 2 orders * 10 min = 30 min; $15 / 0.5 hr = $30/hr.
        assertEquals(30.0, result.estimatedTimeMinutes, 0.0001)
        assertEquals(30.0, result.dollarsPerHour, 0.0001)
    }

    @Test
    fun `time estimate - single non-shop order keeps one base overhead (#1113)`() {
        val result = evaluator.evaluate(offer(pay = 15.0, dist = 4.0), defaultConfig)

        assertEquals(noCostEconomy.basePickupMinutes, result.handlingMinutes!!, 0.0001)
        assertEquals(17.0, result.estimatedTimeMinutes, 0.0001)
        assertEquals(15.0 / (17.0 / 60.0), result.dollarsPerHour, 0.0001)
    }

    @Test
    fun `time estimate - empty orders still carry one base overhead (#1113)`() {
        val parsed = offer(pay = 15.0, dist = 4.0).copy(orders = emptyList())

        val result = evaluator.evaluate(parsed, defaultConfig)

        assertEquals(noCostEconomy.basePickupMinutes, result.handlingMinutes!!, 0.0001)
        assertEquals(17.0, result.estimatedTimeMinutes, 0.0001)
        assertEquals(15.0 / (17.0 / 60.0), result.dollarsPerHour, 0.0001)
    }

    // -------------------------------------------------------------------------
    // Caveat warnings (#80)
    // -------------------------------------------------------------------------

    @Test
    fun `warnings - realistic targets produce no warnings`() {
        val cfg = config(
            metricRule(MetricType.DOLLAR_PER_MILE, 1.50f),
            metricRule(MetricType.ACTIVE_HOURLY, 20.0f),
            metricRule(MetricType.PAYOUT, 8.0f),
        )
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 3.0), cfg)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `warnings - dollar per mile above threshold generates warning`() {
        val cfg = config(metricRule(MetricType.DOLLAR_PER_MILE, 2.50f)) // above $2.00 max
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 3.0), cfg)
        assertEquals(1, result.warnings.size)
        assertTrue(result.warnings[0].contains("2.50"))
    }

    @Test
    fun `warnings - active hourly above threshold generates warning`() {
        val cfg = config(metricRule(MetricType.ACTIVE_HOURLY, 40.0f)) // above $35/hr max
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 3.0), cfg)
        assertEquals(1, result.warnings.size)
        assertTrue(result.warnings[0].contains("40.00"))
    }

    @Test
    fun `warnings - payout above threshold generates warning`() {
        val cfg = config(metricRule(MetricType.PAYOUT, 20.0f)) // above $15 max
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 3.0), cfg)
        assertEquals(1, result.warnings.size)
        assertTrue(result.warnings[0].contains("20.00"))
    }

    @Test
    fun `warnings - multiple unrealistic targets produce multiple warnings`() {
        val cfg = config(
            metricRule(MetricType.DOLLAR_PER_MILE, 3.00f),
            metricRule(MetricType.PAYOUT, 25.0f),
        )
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 3.0), cfg)
        assertEquals(2, result.warnings.size)
    }

    @Test
    fun `warnings - MAX_DISTANCE and ITEM_COUNT never trigger warnings`() {
        val cfg = config(
            metricRule(MetricType.MAX_DISTANCE, 100.0f),
            metricRule(MetricType.ITEM_COUNT, 100.0f),
        )
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 3.0), cfg)
        assertTrue(result.warnings.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Operating cost — full breakdown (#145)
    // -------------------------------------------------------------------------

    @Test
    fun `operating cost - subtracts all cost components from gross pay`() {
        // Construct a fully-populated vehicle and verify each per-mile component
        // contributes to net pay. Distance = 10 mi so per-mile values translate
        // directly to dollar amounts.
        val car = GasCar(
            mpg = 35.0,                                                       // fuel: $0.10/mi → $1.00
            wear = WearProfile(
                tireSetCost = 800.0, tireLifetimeMi = 40_000.0,               // tires: $0.02/mi → $0.20
                oilCost = 60.0, oilIntervalMi = 5_000.0,                      // oil: $0.012/mi → $0.12
                brakesCost = 400.0, brakesIntervalMi = 40_000.0,              // brakes: $0.01/mi → $0.10
                fluidsCost = 150.0, fluidsIntervalMi = 30_000.0,              // fluids: $0.005/mi → $0.05
                miscYearly = 600.0, miscYearlyMi = 12_000.0,                  // misc: $0.05/mi → $0.50
            ),
            fixed = FixedCosts(
                includeDepreciation = true,
                purchasePrice = 28_000.0, totalLifetimeMi = 200_000.0,        // depr: $0.14/mi → $1.40
                insuranceDeltaPerMonth = 30.0,                                // insurance: $0.036/mi → $0.36
                registrationDeltaPerYear = 100.0,                             // reg: $0.01/mi → $0.10
                expectedAnnualMiles = 10_000.0,
            ),
        )
        val economy = UserEconomy(
            vehicleProfile = car, gasPricePerGallon = 3.50,
            phonePlanTotal = 80.0, phonePlanLines = 4, phoneBusinessPercent = 30.0, // phone: $0.0072/mi → $0.072
        )
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 10.0), cfg)
        // Total expected: 1.00 + 0.20 + 0.12 + 0.10 + 0.05 + 0.50 + 1.40 + 0.36 + 0.10 + 0.072 = 3.902
        assertEquals(1.00, result.fuelCostEstimate, 0.001)
        assertEquals(2.902, result.nonFuelCostEstimate, 0.01)
        assertEquals(3.902, result.totalOperatingCost, 0.01)
        assertEquals(10.0 - 3.902, result.netPayAmount, 0.01)
    }

    /** A vehicle whose parts cost nothing except the [fixed] costs a test sets; fuel is free. */
    private fun fixedOnly(fixed: FixedCosts, phone: UserEconomy.() -> UserEconomy = { this }) =
        noCostEconomy.copy(vehicleProfile = TestEconomies.partFreeCar.copy(fixed = fixed)).phone()

    @Test
    fun `operating cost - depreciation toggle off excludes depreciation`() {
        val economy = fixedOnly(FixedCosts(includeDepreciation = false, purchasePrice = 28_000.0, totalLifetimeMi = 200_000.0))
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 10.0), cfg)
        // Depreciation would be $0.14/mi × 10 = $1.40; with toggle off it's $0.
        assertEquals(0.0, result.nonFuelCostEstimate, 0.001)
    }

    @Test
    fun `operating cost - amortizes insurance delta correctly`() {
        // $30/mo × 12 / 10k dash mi = $0.036/mi; 5-mi offer → $0.18 insurance cost
        val economy = fixedOnly(FixedCosts(includeDepreciation = false, insuranceDeltaPerMonth = 30.0, expectedAnnualMiles = 10_000.0))
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 5.0), cfg)
        assertEquals(0.18, result.nonFuelCostEstimate, 0.001)
    }

    @Test
    fun `operating cost - amortizes registration delta correctly`() {
        // $100/yr / 10k dash mi = $0.01/mi; 5-mi offer → $0.05 registration cost
        val economy = fixedOnly(FixedCosts(includeDepreciation = false, registrationDeltaPerYear = 100.0, expectedAnnualMiles = 10_000.0))
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 5.0), cfg)
        assertEquals(0.05, result.nonFuelCostEstimate, 0.001)
    }

    @Test
    fun `operating cost - amortizes phone correctly`() {
        // $80/mo plan / 4 lines = $20/mo your share × 30% dashing = $6/mo
        // × 12 = $72/yr / 10k dash mi = $0.0072/mi; 10-mi offer → $0.072
        val economy = fixedOnly(FixedCosts(includeDepreciation = false, expectedAnnualMiles = 10_000.0)) {
            copy(phonePlanTotal = 80.0, phonePlanLines = 4, phoneBusinessPercent = 30.0)
        }
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 10.0), cfg)
        assertEquals(0.072, result.nonFuelCostEstimate, 0.001)
    }

    @Test
    fun `operating cost - phone not affected by vehicle class change`() {
        // Same phone setup; only the car class differs. Phone cost should be identical.
        val sedanEco = UserEconomy(vehicleProfile = GasCar(GasCarClass.SEDAN), phonePlanTotal = 100.0, phoneBusinessPercent = 50.0)
        val truckEco = UserEconomy(vehicleProfile = GasCar(GasCarClass.TRUCK), phonePlanTotal = 100.0, phoneBusinessPercent = 50.0)
        assertEquals(sedanEco.phoneCostPerMile, truckEco.phoneCostPerMile, 0.0001)
    }

    @Test
    fun `operating cost - zero expected annual dash miles does not divide by zero`() {
        // expectedAnnualMiles = 0 should be coerced; result must be finite.
        val economy = fixedOnly(FixedCosts(includeDepreciation = false, insuranceDeltaPerMonth = 30.0,
            registrationDeltaPerYear = 100.0, expectedAnnualMiles = 0.0)) { copy(phonePlanTotal = 80.0) }
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 5.0), cfg)
        // Should not be NaN/Infinity; finite even if large
        assertTrue(result.nonFuelCostEstimate.isFinite())
    }

    @Test
    fun `operating cost - a bicycle whose parts cost nothing has no operating cost at any pump price`() {
        val bike = Bicycle(wear = WearProfile(tireSetCost = 0.0, brakesCost = 0.0, chainCost = 0.0, miscYearly = 0.0),
            fixed = FixedCosts(includeDepreciation = false))
        val economy = UserEconomy(vehicleProfile = bike, gasPricePerGallon = 100.0)
        assertEquals(0.0, economy.fuelCostPerMile, 0.0)
        assertEquals(0.0, economy.operatingCostPerMile, 0.0)
    }

    @Test
    fun `operating cost - EV has non-fuel costs and charges electricity, not gas`() {
        val ev = ElectricCar(
            wear = WearProfile(tireSetCost = 1_000.0, tireLifetimeMi = 35_000.0),
            fixed = FixedCosts(includeDepreciation = true, purchasePrice = 40_000.0, totalLifetimeMi = 200_000.0),
        )
        val economy = UserEconomy(vehicleProfile = ev, gasPricePerGallon = 100.0, electricityPricePerKwh = 0.20)
        assertEquals(VehiclePresets.EV_KWH_PER_100_MI / 100.0 * 0.20, economy.fuelCostPerMile, 1e-12)
        assertTrue("EV non-fuel cost should be positive", economy.nonFuelCostPerMile > 0.0)
    }

    @Test
    fun `operating cost - isUsingDefaults true when userSetFields empty`() {
        val economy = UserEconomy()
        assertTrue(economy.isUsingDefaults)
    }

    @Test
    fun `operating cost - isUsingDefaults false when every field is user-set`() {
        val allFields = EconomyField.entries.toSet()
        val economy = UserEconomy(userSetFields = allFields)
        assertEquals(false, economy.isUsingDefaults)
    }

    @Test
    fun `operating cost - breakdown sums to total`() {
        // Invariant: fuelCostEstimate + nonFuelCostEstimate == totalOperatingCost
        val car = GasCar(
            mpg = 30.0,
            wear = WearProfile(tireSetCost = 800.0, tireLifetimeMi = 40_000.0, oilCost = 60.0, oilIntervalMi = 5_000.0),
            fixed = FixedCosts(includeDepreciation = true, purchasePrice = 28_000.0, totalLifetimeMi = 200_000.0),
        )
        val economy = UserEconomy(vehicleProfile = car, gasPricePerGallon = 3.50)
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 7.5), cfg)
        assertEquals(
            result.totalOperatingCost,
            result.fuelCostEstimate + result.nonFuelCostEstimate,
            0.0001,
        )
    }

    @Test
    fun `operating cost - evaluator carries isUsingDefaults through to result`() {
        val partial = UserEconomy(
            userSetFields = setOf(EconomyField.VEHICLE_CLASS, EconomyField.GAS_PRICE),
        )
        val cfg = EvaluationConfig(rules = listOf(metricRule(MetricType.PAYOUT, 10.0f)), userEconomy = partial)
        val result = evaluator.evaluate(offer(pay = 10.0, dist = 5.0), cfg)
        assertTrue(result.isUsingDefaults)
    }
    @Test
    fun `handling provenance is populated on every evaluation return path`() {
        val shop = offer(itemCount = 30, orderType = OrderType.SHOP_FOR_ITEMS)
        val mixed = shop.copy(orders = shop.orders + offer().orders.single().copy(orderIndex = 1))
        val configs = listOf(
            defaultConfig,
            defaultConfig.copy(allowShopping = false),
            defaultConfig.copy(protectStatsMode = true),
            defaultConfig.copy(rules = emptyList()),
            defaultConfig.copy(rules = listOf(blockRule("Test Store"))),
        )
        for (config in configs) {
            for (parsed in listOf(shop, mixed, offer())) {
                for (distance in listOf(3.0, null)) {
                    val result = evaluator.evaluate(parsed.copy(distanceMiles = distance), config)
                    val isShop = parsed.isShop
                    val legs = if (parsed == mixed) 1 else 0
                    val expected = if (isShop) {
                        maxOf(30 / noCostEconomy.effectiveShopItemsPerMinute, noCostEconomy.basePickupMinutes) +
                            legs * noCostEconomy.basePickupMinutes
                    } else noCostEconomy.basePickupMinutes
                    assertEquals(expected, result.handlingMinutes!!, 0.000001)
                    assertEquals(legs, result.nonShopLegs)
                    assertEquals(noCostEconomy.effectiveShopItemsPerMinute, result.pricedShopItemsPerMinute!!, 0.0)
                    assertEquals(noCostEconomy.basePickupMinutes, result.pricedBasePickupMinutes!!, 0.0)
                    assertEquals((distance ?: 0.0) * noCostEconomy.avgMinutesPerMile + expected, result.estimatedTimeMinutes, 0.000001)
                }
            }
        }
    }

    @Test
    fun `ParsedOffer isShop recognizes shopping and pickup-only orders`() {
        assertTrue(offer(orderType = OrderType.SHOP_FOR_ITEMS).isShop)
        assertFalse(offer(orderType = OrderType.PICKUP).isShop)
    }


    @Test fun `time learning resolves independently from each explicit override including seed values`() {
        val platform = Platform.entries.first { it != Platform.Unknown }
        for (n in listOf(10, 40)) {
            val learned = LearnedTimeConstants(TimeConstantPair(2.0, 8.0), n)
            val automatic = TimeConstants.blend(defaultConfig.travelSeed, learned)
            for (overrides in listOf(emptySet(), setOf(EconomyField.AVG_MIN_PER_MILE),
                setOf(EconomyField.BASE_PICKUP_MIN), setOf(EconomyField.AVG_MIN_PER_MILE, EconomyField.BASE_PICKUP_MIN))) {
                val cfg = defaultConfig.copy(timeConstants = mapOf(platform to learned),
                    userEconomy = noCostEconomy.copy(userSetFields = overrides)).forPlatform(platform)
                val pace = if (EconomyField.AVG_MIN_PER_MILE in overrides) 2.5 else automatic.minutesPerMile
                val overhead = if (EconomyField.BASE_PICKUP_MIN in overrides) 7.0 else automatic.stopOverheadMinutes
                val result = evaluator.evaluate(offer(dist = 4.0), cfg)
                assertEquals(4 * pace + overhead, result.estimatedTimeMinutes, 1e-9)
                assertEquals(overhead, result.pricedBasePickupMinutes!!, 1e-9)
            }
        }
        val cfg = defaultConfig.copy(timeConstants = mapOf(platform to LearnedTimeConstants(TimeConstantPair(2.0, 8.0), 10)),
            userEconomy = noCostEconomy.copy(avgMinutesPerMile = 4.0, basePickupMinutes = 12.0,
                userSetFields = setOf(EconomyField.AVG_MIN_PER_MILE))).forPlatform(platform)
        assertEquals(4.0, cfg.userEconomy.effectiveAvgMinutesPerMile, 0.0)
        assertEquals(7.5, cfg.userEconomy.effectiveBasePickupMinutes, 0.0)
        val other = Platform.entries.first { it != platform && it != Platform.Unknown }
        val switched = cfg.forPlatform(other).userEconomy
        assertEquals(null, switched.learnedMinutesPerMile)
        assertEquals(null, switched.learnedStopOverheadMinutes)
        assertEquals(0, switched.timeConstantSampleCount)
        assertEquals(4.0, switched.effectiveAvgMinutesPerMile, 0.0)
        assertEquals(cfg.travelSeed.stopOverheadMinutes, switched.effectiveBasePickupMinutes, 0.0)
        assertEquals(4 * 4.0 + 7.0, OfferSimulation.simulate(10.0, 4.0, cfg).estimatedTimeMinutes, 0.0)
    }

    @Test fun `effective overhead multiplies per order and floors shops and mixed offers`() {
        val economy = noCostEconomy.copy(learnedMinutesPerMile = 2.0, learnedStopOverheadMinutes = 8.0,
            timeConstantSampleCount = 10)
        val cfg = defaultConfig.copy(userEconomy = economy)
        val single = offer(dist = 4.0)
        val pickup = single.orders.single()
        val shop = pickup.copy(orderType = OrderType.SHOP_FOR_ITEMS, itemCount = 1)
        for (orders in listOf(listOf(pickup, pickup), listOf(shop, pickup), listOf(shop))) {
            val result = evaluator.evaluate(single.copy(orders = orders), cfg)
            assertEquals(9.0 + 7.5 * orders.size, result.estimatedTimeMinutes, 1e-9)
            assertEquals(7.5, result.pricedBasePickupMinutes!!, 0.0)
        }
    }

    @Test fun `every verdict freezes the effective overhead`() {
        val eco = noCostEconomy.copy(learnedMinutesPerMile = 2.0, learnedStopOverheadMinutes = 8.0,
            timeConstantSampleCount = 10)
        val cfg = defaultConfig.copy(userEconomy = eco)
        val cases = listOf(
            offer() to cfg,
            offer(dist = null) to cfg,
            offer() to cfg.copy(protectStatsMode = true),
            offer(orderType = OrderType.SHOP_FOR_ITEMS) to cfg.copy(allowShopping = false),
            offer() to cfg.copy(rules = listOf(blockRule("Test Store"))),
            offer() to cfg.copy(rules = listOf(reviewRule("Test Store"))),
            offer() to cfg.copy(rules = listOf(ScoringRule.MetricRule("hard", metricType = MetricType.PAYOUT,
                targetValue = 100.0f, autoDeclineOnFail = true))),
        )
        cases.forEach { (input, config) ->
            assertEquals(7.5, evaluator.evaluate(input, config).pricedBasePickupMinutes!!, 0.0)
        }
    }

}
