package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.evaluation.EvaluationConfig
import cloud.trotter.log.gig.domain.evaluation.MetricType
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluator
import cloud.trotter.log.gig.domain.evaluation.ScoringRule
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OfferIntent
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.TaskSubFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1733: accepting an offer whose pay never parsed records no gross and no net on the job. That holds for an
 * evaluation stored before `payKnown` existed too: a pending or pooled offer survives recovery with the old
 * evaluation, which decodes as pay known and carries a `$0` gross and a negative net.
 */
class UnreadPayAcceptTest {

    private val stepper = PlatformRegionStepper()
    private val flowStepper = FlowRegionStepper()
    private val policy = TransitionPolicy()
    private val config = EvaluationConfig(
        rules = listOf(ScoringRule.MetricRule(id = "payout", metricType = MetricType.PAYOUT, targetValue = 7.0f)),
    )

    private fun parsed(pay: Double?) = ParsedOffer(
        offerHash = "offer-1", payAmount = pay, distanceMiles = 6.0, timeToCompleteMinutes = 30L,
    )

    /** An evaluation as a build before #1733 stored it: the unread pay scored as `$0`, no `payKnown` field. */
    private fun legacyEvaluation(): OfferEvaluation {
        val scoredZero = OfferEvaluator().evaluate(parsed(0.0), config)
        val stored = StateJson.encodeToJsonElement(OfferEvaluation.serializer(), scoredZero).jsonObject
        assertTrue("precondition: the field is written today", "payKnown" in stored)
        val legacyJson = JsonObject(stored - "payKnown").toString()
        return StateJson.decodeFromString(OfferEvaluation.serializer(), legacyJson)
    }

    private fun accept(parsedOffer: ParsedOffer, evaluation: OfferEvaluation): PlatformRegion {
        val offer = PendingOffer(
            offerHash = parsedOffer.offerHash,
            offerFields = ParsedFields.OfferFields(parsedOffer = parsedOffer),
            presentedAt = 500L,
            evaluation = evaluation,
            returnFlow = Flow.Idle,
            lastClickIntent = OfferIntent.ACCEPT,
            acceptClickAt = 500L,
            acceptedAt = 500L,
        )
        val region = PlatformRegion(
            platform = Platform.DoorDash, mode = Mode.Online, session = Session("sess-1", startedAt = 100L),
            pendingOffers = listOf(offer),
        )
        val obs = Observation.Screen(
            timestamp = 1_000L, captureId = null, ruleId = "doordash.screen.pickup_nav",
            metadata = ReplayMetadata.EMPTY, flow = Flow.TaskPickupNavigation, modeHint = Mode.Online,
            parsed = ParsedFields.TaskFields(phase = TaskPhase.PICKUP, subFlow = TaskSubFlow.NAVIGATION, storeName = "Store"),
        )
        val prevFlow = FlowRegion(flow = Flow.Idle, activePlatform = Platform.DoorDash)
        return stepper.step(region, prevFlow, flowStepper.step(prevFlow, obs), obs, policy)
    }

    @Test
    fun `a recovered pre-change evaluation of an unread pay records no gross and no net`() {
        val legacy = legacyEvaluation()
        assertTrue("precondition: the stored evaluation decodes as pay known", legacy.payKnown)
        assertEquals("precondition: it carries the $0 gross", 0.0, legacy.payAmount, 0.0)
        assertTrue("precondition: and a negative net", legacy.netPayAmount < 0.0)

        val job = accept(parsed(null), legacy).activeJob!!
        val economics = job.acceptedOffers.single()
        assertNull(economics.payAmount)
        assertNull(economics.netPay)
        assertNull(job.blendedNetPay)
        assertNull(job.offerPayTotal)
    }

    @Test
    fun `an unread pay evaluated today records no gross and no net`() {
        val unread = parsed(null)
        val evaluation = OfferEvaluator().evaluate(unread, config)
        assertFalse(evaluation.payKnown)
        val economics = accept(unread, evaluation).activeJob!!.acceptedOffers.single()
        assertNull(economics.payAmount)
        assertNull(economics.netPay)
    }

    @Test
    fun `an offer with pay records its gross and net`() {
        val paid = parsed(12.0)
        val evaluation = OfferEvaluator().evaluate(paid, config)
        val economics = accept(paid, evaluation).activeJob!!.acceptedOffers.single()
        assertEquals(12.0, economics.payAmount!!, 0.0)
        assertEquals(evaluation.netPayAmount, economics.netPay!!, 0.0)
    }
}
