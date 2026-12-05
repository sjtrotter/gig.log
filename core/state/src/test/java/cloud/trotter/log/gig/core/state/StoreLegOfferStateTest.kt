package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.RegionDecisions
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.evaluation.OfferAction
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.evaluation.OfferQuality
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import cloud.trotter.log.gig.domain.model.offer.PickupLeg
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.PooledOffer
import cloud.trotter.log.gig.domain.state.PoolEntryVia
import cloud.trotter.log.gig.domain.state.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1729 — the state layer only CARRIES the store leg: the transient `pickupLeg` on the offer, the presentation's
 * instance key on the evaluation request, and one generic diff (same hash, the address appears) that hands the address
 * to the evaluation waiting at the edge. No step branches on the basis or the platform.
 *
 * - The address frame is an address hand-over only: no second receive, no cancel, no speak.
 * - An offer with no leg emits nothing new on a same-hash frame.
 * - A result that waited lands only on the presentation that asked; one without an instance key lands as before.
 * - A snapshot of a pending offer drops the leg.
 */
class StoreLegOfferStateTest {

    private val stepper = PlatformRegionStepper()
    private val policy = TransitionPolicy()
    private val effectMap = EffectMap()

    private val platform = Platform.Instacart
    private val address = PickupAddress.parse("300 Sample St")!!

    private fun parsed(hash: String) = ParsedOffer(offerHash = hash, payAmount = 12.05, distanceMiles = 3.4)

    private fun fields(hash: String, leg: PickupLeg?) = ParsedFields.OfferFields(parsedOffer = parsed(hash), pickupLeg = leg)

    private fun pending(hash: String, leg: PickupLeg?, presentedAt: Long = 1_000L, evaluation: OfferEvaluation? = null) =
        PendingOffer(
            offerHash = hash,
            offerFields = fields(hash, leg),
            presentedAt = presentedAt,
            evaluation = evaluation,
            returnFlow = Flow.Idle,
            sourceRuleId = "instacart.screen.batch_offer",
            instanceId = "instacart:$presentedAt",
        )

    private fun region(vararg offers: PendingOffer) = PlatformRegion(
        platform = platform,
        mode = Mode.Online,
        session = Session("sess-1", startedAt = 100L),
        pendingOffers = offers.toList(),
    )

    private fun frame(t: Long, hash: String, leg: PickupLeg?) = Observation.Screen(
        timestamp = t, captureId = null, ruleId = "instacart.screen.batch_offer",
        metadata = ReplayMetadata.EMPTY, flow = Flow.OfferPresented, modeHint = Mode.Online,
        parsed = fields(hash, leg),
    )

    private fun evaluation() = OfferEvaluation(
        action = OfferAction.ACCEPT, score = 1.0, qualityLevel = OfferQuality.GOOD,
        payAmount = 12.05, fuelCostEstimate = 0.5, netPayAmount = 11.55, distanceMiles = 5.2,
        dollarsPerMile = 2.2, dollarsPerHour = 20.0, estimatedTimeMinutes = 30.0,
        itemCount = 2.0, merchantName = "Unknown Store",
    )

    private fun loopback(t: Long, hash: String, instanceKey: String?) = Observation.Loopback(
        timestamp = t, effect = Observation.Loopback.EFFECT_OFFER_EVALUATED, targetPlatform = platform,
        payload = ObservationPayload.EvaluationResult(OfferAction.ACCEPT.name, hash, evaluation(), instanceKey),
    )

    private fun step(prev: PlatformRegion, obs: Observation): Pair<PlatformRegion, List<AppEffect>> {
        val step = stepper.stepWithDecisions(
            prev, FlowRegion(flow = Flow.OfferPresented), FlowRegion(flow = Flow.OfferPresented), obs, policy,
        )
        return step.region to effectMap.diffOfferLifecycle(prev, step.region, obs, "sess-1", step.decisions)
    }

    @Test
    fun `the first frame asks for one evaluation carrying the leg and the presentation`() {
        val (next, fx) = step(region(), frame(1_000L, "H1", PickupLeg(null)))
        val request = fx.filterIsInstance<AppEffect.EvaluateOffer>().single()
        assertFalse(request.addressRefresh)
        assertEquals(PickupLeg(null), request.pickupLeg)
        assertEquals(next.presentedOffer()!!.instanceKey, request.instanceKey)
        assertEquals(1, fx.count { it is AppEffect.LogEvent && it.event.type == AppEventType.OFFER_RECEIVED })
    }

    @Test
    fun `the frame that first shows the address hands it over, with no receive, no cancel and no speak`() {
        val prev = region(pending("H1", PickupLeg(null)))
        val (next, fx) = step(prev, frame(1_300L, "H1", PickupLeg(address)))
        val handOver = fx.filterIsInstance<AppEffect.EvaluateOffer>().single()
        assertTrue(handOver.addressRefresh)
        assertEquals(address, handOver.pickupLeg?.address)
        assertEquals(prev.pendingOffers.single().instanceKey, handOver.instanceKey)
        assertFalse(fx.any { it is AppEffect.LogEvent })
        assertFalse(fx.any { it is AppEffect.CancelOfferNotification })
        assertFalse(fx.any { it is AppEffect.SpeakOffer || it is AppEffect.PostOfferChat || it is AppEffect.PostOfferNotification })
        assertEquals("the same presentation, its fields refreshed", address, next.presentedOffer()!!.offerFields.pickupLeg?.address)
        assertEquals(1_000L, next.presentedOffer()!!.presentedAt)
    }

    @Test
    fun `a later frame with the address already known hands nothing over`() {
        val prev = region(pending("H1", PickupLeg(address)))
        val (_, fx) = step(prev, frame(1_600L, "H1", PickupLeg(address)))
        assertTrue(fx.none { it is AppEffect.EvaluateOffer })
    }

    @Test
    fun `an offer with no leg emits nothing new on a same-hash frame`() {
        val prev = region(pending("H1", null))
        val (_, fx) = step(prev, frame(1_300L, "H1", null))
        assertTrue(fx.none { it is AppEffect.EvaluateOffer })
        assertTrue(fx.none { it is AppEffect.LogEvent })
    }

    @Test
    fun `a pinned result lands on its presentation and speaks once`() {
        val prev = region(pending("H1", PickupLeg(address)))
        val key = prev.pendingOffers.single().instanceKey
        val (next, fx) = step(prev, loopback(2_000L, "H1", key))
        assertNotNull(next.presentedOffer()!!.evaluation)
        assertEquals(1, fx.count { it is AppEffect.SpeakOffer })
    }

    @Test
    fun `a pinned result for a presentation that is gone lands nowhere, not on a later showing of the same offer`() {
        // The batch was left and opened again: same hash, a new presentation. The old request's result must not land.
        val prev = region(pending("H1", PickupLeg(address), presentedAt = 5_000L))
        val (next, fx) = step(prev, loopback(6_000L, "H1", "instacart:1000"))
        assertNull(next.presentedOffer()!!.evaluation)
        assertTrue(fx.none { it is AppEffect.SpeakOffer })
    }

    @Test
    fun `a pinned result lands on its own pooled presentation`() {
        val gone = pending("H1", PickupLeg(address), presentedAt = 1_000L)
        val showing = pending("H1", PickupLeg(address), presentedAt = 5_000L)
        val prev = region(showing).copy(offerPool = listOf(PooledOffer(gone, leftAt = 4_000L, via = PoolEntryVia.FRAME, sessionId = "sess-1", candidateStoreKeys = emptySet())))
        val (next, _) = step(prev, loopback(6_000L, "H1", gone.instanceKey))
        assertNull("the showing presentation is not the one that asked", next.presentedOffer()!!.evaluation)
        assertNotNull(next.offerPool.single().offer.evaluation)
    }

    @Test
    fun `an unpinned result lands as it always has`() {
        val prev = region(pending("H1", null))
        val (next, _) = step(prev, loopback(2_000L, "H1", null))
        assertNotNull(next.presentedOffer()!!.evaluation)
    }

    @Test
    fun `a snapshot of a pending offer drops the leg`() {
        val withLeg = pending("H1", PickupLeg(address))
        val json = StateJson.encodeToString(PendingOffer.serializer(), withLeg)
        assertFalse("the address never reaches a snapshot", json.contains("Sample St"))
        assertFalse(json.contains("pickupLeg"))
        val restored = StateJson.decodeFromString(PendingOffer.serializer(), json)
        assertNull(restored.offerFields.pickupLeg)
        assertEquals(withLeg.copy(offerFields = withLeg.offerFields.copy(pickupLeg = null)), restored)
    }

    @Test
    fun `the diff reads parsed data only, so an empty decision set changes nothing`() {
        val prev = region(pending("H1", PickupLeg(null)))
        val next = region(pending("H1", PickupLeg(address)))
        val fx = effectMap.diffOfferLifecycle(prev, next, frame(1_300L, "H1", PickupLeg(address)), "sess-1", RegionDecisions.NONE)
        assertEquals(1, fx.count { it is AppEffect.EvaluateOffer && it.addressRefresh })
    }
}
