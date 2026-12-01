package cloud.trotter.log.gig.domain.evaluation

import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import cloud.trotter.log.gig.domain.model.vehicle.VehicleClass
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1733: an offer whose pay never parsed gets no verdict, the same shape as a missing distance (#936). Scoring it as a
 * `$0` offer gave a fabricated loss, a negative `$/hr` and a DECLINE, and the fold froze those into history.
 */
class OfferEvaluatorMissingPayTest {

    private val encodeAll = Json { encodeDefaults = true }

    private val evaluator = OfferEvaluator()

    /** A costly economy, so a net figure computed off a `$0` pay would be visibly negative. */
    private val economy = UserEconomy(vehicleClass = VehicleClass.SEDAN, vehicleMpg = 20.0, gasPricePerGallon = 4.0)

    private fun config(vararg rules: ScoringRule) = EvaluationConfig(
        rules = rules.toList().ifEmpty { listOf(payoutRule()) }, userEconomy = economy,
    )

    private fun payoutRule() = ScoringRule.MetricRule(id = "payout", metricType = MetricType.PAYOUT, targetValue = 7.0f)

    private fun offer(pay: Double?, dist: Double? = 6.0, store: String = "Test Store", shop: Boolean = false) =
        ParsedOffer(
            offerHash = "h", payAmount = pay, distanceMiles = dist, itemCount = if (shop) 20 else 1,
            orders = listOf(
                ParsedOrder(
                    orderIndex = 0, orderType = if (shop) OrderType.SHOP_FOR_ITEMS else OrderType.PICKUP,
                    storeName = store, itemCount = if (shop) 20 else 1, isItemCountEstimated = false, badges = emptySet(),
                ),
            ),
        )

    private fun assertNoPayMetrics(result: OfferEvaluation) {
        assertFalse(result.payKnown)
        assertFalse(result.hasPayMetrics)
        assertEquals(0.0, result.payAmount, 0.0)
        assertEquals(0.0, result.netPayAmount, 0.0)
        assertEquals(0.0, result.dollarsPerMile, 0.0)
        assertEquals(0.0, result.dollarsPerHour, 0.0)
    }

    @Test
    fun `an unread pay gets no verdict, not a scored zero`() {
        val result = evaluator.evaluate(offer(pay = null), config())
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertEquals(0.0, result.score, 0.0)
        assertNoPayMetrics(result)
    }

    @Test
    fun `an unread pay keeps the distance, cost and time it does not depend on`() {
        val paid = evaluator.evaluate(offer(pay = 12.0), config())
        val unpaid = evaluator.evaluate(offer(pay = null), config())
        assertTrue(unpaid.hasDistanceMetrics)
        assertEquals(6.0, unpaid.distanceMiles, 0.0)
        assertTrue(unpaid.fuelCostEstimate > 0.0)
        assertEquals(paid.fuelCostEstimate, unpaid.fuelCostEstimate, 0.0)
        assertEquals(paid.nonFuelCostEstimate, unpaid.nonFuelCostEstimate, 0.0)
        assertEquals(paid.totalOperatingCost, unpaid.totalOperatingCost, 0.0)
        assertEquals(paid.operatingCostPerMile, unpaid.operatingCostPerMile, 0.0)
        assertEquals(paid.estimatedTimeMinutes, unpaid.estimatedTimeMinutes, 0.0)
        assertEquals(paid.handlingMinutes, unpaid.handlingMinutes)
        assertEquals(paid.itemCount, unpaid.itemCount, 0.0)
        assertEquals(paid.merchantName, unpaid.merchantName)
    }

    @Test
    fun `the pay-independent verdicts keep their precedence, as for a missing distance`() {
        val shopOff = evaluator.evaluate(offer(pay = null, shop = true), config().copy(allowShopping = false))
        assertEquals(OfferAction.DECLINE, shopOff.action)
        assertEquals(OfferQuality.SHOP_DECLINED, shopOff.qualityLevel)
        assertNoPayMetrics(shopOff)

        val blocked = evaluator.evaluate(offer(pay = null, store = "Taco Bell"),
            config(payoutRule(), ScoringRule.MerchantRule(id = "b", storeName = "Taco Bell", action = MerchantAction.BLOCK)))
        assertEquals(OfferAction.DECLINE, blocked.action)
        assertEquals(OfferQuality.BLOCKED, blocked.qualityLevel)
        assertNoPayMetrics(blocked)

        val protect = evaluator.evaluate(offer(pay = null), config().copy(protectStatsMode = true))
        assertEquals(OfferAction.ACCEPT, protect.action)
        assertEquals(OfferQuality.PROTECTED, protect.qualityLevel)
        assertNoPayMetrics(protect)
    }

    @Test
    fun `a review-listed store is not reviewed without a pay, as without a distance`() {
        val review = ScoringRule.MerchantRule(id = "r", storeName = "Test Store", action = MerchantAction.MANUAL_REVIEW)
        val result = evaluator.evaluate(offer(pay = null), config(payoutRule(), review))
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertEquals(OfferAction.NOTHING, evaluator.evaluate(offer(pay = 12.0, dist = null), config(payoutRule(), review)).action)
    }

    @Test
    fun `no scoring rules and no pay is no verdict with no pay figures`() {
        val cfg = EvaluationConfig(rules = emptyList(), userEconomy = economy)
        val result = evaluator.evaluate(offer(pay = null), cfg)
        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertNoPayMetrics(result)
    }

    @Test
    fun `no pay and no distance is no verdict with neither set of figures`() {
        val result = evaluator.evaluate(offer(pay = null, dist = null), config())
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertFalse(result.hasDistanceMetrics)
        assertNoPayMetrics(result)
    }

    @Test
    fun `an incremental quote keeps its shape and only flags the unread pay`() {
        val incremental = offer(pay = null).copy(quoteBasis = OfferQuoteBasis.INCREMENTAL, timeToCompleteMinutes = 4L)
        val result = evaluator.evaluate(incremental, config())
        assertEquals(OfferAction.NOTHING, result.action)
        assertEquals(OfferQuality.UNKNOWN, result.qualityLevel)
        assertEquals(0.0, result.netPayAmount, 0.0)
        assertEquals(6.0, result.distanceMiles, 0.0)
        assertFalse(result.payKnown)
        assertFalse(result.hasPayMetrics)
    }

    @Test
    fun `an offer with pay is scored and its pay figures are measurements`() {
        val result = evaluator.evaluate(offer(pay = 12.0), config())
        assertTrue(result.payKnown)
        assertTrue(result.hasPayMetrics)
        assertEquals(12.0, result.payAmount, 0.0)
        assertEquals(12.0 - result.totalOperatingCost, result.netPayAmount, 1e-9)
        assertTrue(result.qualityLevel != OfferQuality.UNKNOWN)
    }

    @Test
    fun `an evaluation stored without the field reads as pay known`() {
        val stored = evaluator.evaluate(offer(pay = 12.0), config())
        val withField = encodeAll.encodeToJsonElement(stored).jsonObject
        assertTrue("payKnown" in withField)
        val legacy = JsonObject(withField - "payKnown").toString()
        val decoded = Json.decodeFromString<OfferEvaluation>(legacy)
        assertTrue(decoded.payKnown)
        assertEquals(stored, decoded)
    }

    @Test
    fun `scoredFor drops a stored evaluation whose parsed pay is null`() {
        // An evaluation made before #1733 scored the unread pay as $0 and carries no payKnown field.
        val legacy = evaluator.evaluate(offer(pay = 0.0), config())
        assertTrue(legacy.payKnown)
        assertNull(legacy.scoredFor(offer(pay = null)))
        assertSame(legacy, legacy.scoredFor(offer(pay = 0.0)))
        assertSame(legacy, legacy.scoredFor(null))
        assertNull(evaluator.evaluate(offer(pay = null), config()).scoredFor(null))
    }

    @Test
    fun `withVerdictFor clears a fabricated verdict and keeps a pay-independent one`() {
        val legacy = evaluator.evaluate(offer(pay = 0.0), config())
        assertEquals(OfferAction.DECLINE, legacy.action)
        val read = legacy.withVerdictFor(offer(pay = null))
        assertEquals(OfferAction.NOTHING, read.action)
        assertEquals(OfferQuality.UNKNOWN, read.qualityLevel)
        assertSame(legacy, legacy.withVerdictFor(offer(pay = 0.0)))

        val blocked = legacy.copy(action = OfferAction.DECLINE, qualityLevel = OfferQuality.BLOCKED)
        assertSame(blocked, blocked.withVerdictFor(offer(pay = null)))
    }
}
