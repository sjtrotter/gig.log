package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.evaluation.EvaluationConfig
import cloud.trotter.log.gig.domain.evaluation.MerchantAction
import cloud.trotter.log.gig.domain.evaluation.MetricType
import cloud.trotter.log.gig.domain.evaluation.OfferAction
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluator
import cloud.trotter.log.gig.domain.evaluation.OfferQuality
import cloud.trotter.log.gig.domain.evaluation.ScoringRule
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import cloud.trotter.log.gig.domain.model.vehicle.VehicleClass
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1733: an offer whose pay never parsed folds unscored, with null estimated pay figures and score and an UNKNOWN
 * quality. That holds for an event recorded before the fix too, whose stored evaluation scored the unread pay as `$0`
 * (a fabricated loss and a DECLINE); the fold reads it through the payload's parsed pay.
 */
class UnreadPayOfferFoldTest {
    private var seq = 0L

    private fun ev(type: AppEventType, at: Long, payload: AppEventPayload) = SequencedAppEvent(
        sequenceId = ++seq,
        event = AppEvent(type = type, occurredAt = at, sessionId = "S", payload = payload),
    )

    private val ctx = RecordFolds.foldEvent(
        ev(AppEventType.DASH_START, 0, SessionStartPayload("S", Platform.DoorDash.name, 0, SessionStartSource.INTERACTION, "x")),
        null, 0.3,
    ).context

    private val payout = ScoringRule.MetricRule(id = "payout", metricType = MetricType.PAYOUT, targetValue = 7.0f)
    private val config = EvaluationConfig(
        rules = listOf(payout),
        userEconomy = UserEconomy(vehicleClass = VehicleClass.SEDAN, vehicleMpg = 20.0, gasPricePerGallon = 4.0),
    )

    private fun parsed(pay: Double?) = ParsedOffer(
        offerHash = "h", payAmount = pay, distanceMiles = 6.0, itemCount = 1,
        orders = listOf(ParsedOrder(0, OrderType.PICKUP, "Store", 1, false, emptySet())),
    )

    private fun fold(parsed: ParsedOffer, evaluation: OfferEvaluation) = RecordFolds.foldEvent(
        ev(
            AppEventType.OFFER_NOT_TAKEN, 10,
            OfferPayload(
                offerHash = "h", parsedOffer = parsed, evaluation = evaluation,
                outcome = AppEventType.OFFER_NOT_TAKEN, presentedAt = 1, decidedAt = 10, returnFlow = Flow.Idle,
            ),
        ),
        ctx, 0.3,
    ).offer!!

    private fun assertUnscored(offer: OfferFold) {
        assertNull(offer.payAmount)
        assertNull(offer.score)
        assertNull(offer.estNetPay)
        assertNull(offer.estDollarsPerHour)
        assertNull(offer.estDollarsPerMile)
        assertEquals(OfferAction.NOTHING.name, offer.action)
        assertEquals(OfferQuality.UNKNOWN.name, offer.quality)
        // The figures that never read pay still record.
        assertNotNull(offer.estTimeMinutes)
        assertNotNull(offer.estFuelPerMile)
        assertEquals(config.userEconomy.operatingCostPerMile, offer.estOperatingCostPerMile!!, 1e-9)
    }

    @Test fun `an unread pay folds unscored`() {
        val unread = parsed(null)
        assertUnscored(fold(unread, OfferEvaluator().evaluate(unread, config)))
    }

    @Test fun `an event recorded before the fix, scored as a zero pay, folds unscored too`() {
        val legacy = OfferEvaluator().evaluate(parsed(0.0), config)
        assertEquals("precondition: the old evaluation declined", OfferAction.DECLINE, legacy.action)
        assertTrue("precondition: the old evaluation froze a loss", legacy.netPayAmount < 0.0)
        assertUnscored(fold(parsed(null), legacy))
    }

    @Test fun `a pay-independent verdict recorded before the fix stands`() {
        val blockConfig = config.copy(rules = listOf(payout,
            ScoringRule.MerchantRule(id = "b", storeName = "Store", action = MerchantAction.BLOCK)))
        val legacy = OfferEvaluator().evaluate(parsed(0.0), blockConfig)
        val offer = fold(parsed(null), legacy)
        assertEquals(OfferAction.DECLINE.name, offer.action)
        assertEquals(OfferQuality.BLOCKED.name, offer.quality)
        assertNull(offer.estNetPay)
    }

    @Test fun `an offer with pay folds its estimates as before`() {
        val paid = parsed(12.0)
        val evaluation = OfferEvaluator().evaluate(paid, config)
        val offer = fold(paid, evaluation)
        assertEquals(12.0, offer.payAmount!!, 0.0)
        assertEquals(evaluation.score, offer.score!!, 0.0)
        assertEquals(evaluation.netPayAmount, offer.estNetPay!!, 0.0)
        assertEquals(evaluation.dollarsPerHour, offer.estDollarsPerHour!!, 0.0)
        assertEquals(evaluation.dollarsPerMile, offer.estDollarsPerMile!!, 0.0)
        assertEquals(evaluation.action.name, offer.action)
        assertEquals(evaluation.qualityLevel.name, offer.quality)
    }
}
