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
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.PooledOffer
import cloud.trotter.log.gig.domain.state.PoolEntryVia
import cloud.trotter.log.gig.domain.state.Regions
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
 *
 * #1773 — a restore of an offer whose evaluation was still at the edge asks for it once more: the first card frame
 * after the restore emits one full retry for the same presentation, and nothing else changes.
 */
class StoreLegOfferStateTest {

    private val stepper = PlatformRegionStepper()
    private val policy = TransitionPolicy()
    private val effectMap = EffectMap()

    private val platform = Platform.Instacart
    private val address = PickupAddress.parse("300 Sample St")!!

    private fun parsed(hash: String) = ParsedOffer(offerHash = hash, payAmount = 12.05, distanceMiles = 3.4)

    private fun fields(hash: String, leg: PickupLeg?) = ParsedFields.OfferFields(parsedOffer = parsed(hash), pickupLeg = leg)

    private fun pending(
        hash: String,
        leg: PickupLeg?,
        presentedAt: Long = 1_000L,
        evaluation: OfferEvaluation? = null,
        firstEvalLandedAt: Long? = null,
    ) =
        PendingOffer(
            offerHash = hash,
            offerFields = fields(hash, leg),
            presentedAt = presentedAt,
            evaluation = evaluation,
            returnFlow = Flow.Idle,
            sourceRuleId = "instacart.screen.batch_offer",
            instanceId = "instacart:$presentedAt",
            firstEvalLandedAt = firstEvalLandedAt,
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

    /** [crashed] through a snapshot round trip (the leg is transient) and the recovery hygiene, as a restart sees it. */
    private fun restored(crashed: PlatformRegion, nowMs: Long = 30_000L): PlatformRegion =
        snapshotted(crashed).asState().recoveryHygiene(nowMs).regions.platforms.getValue(platform)

    private fun snapshotted(region: PlatformRegion): PlatformRegion {
        val json = StateJson.encodeToString(AppState.serializer(), region.asState())
        return StateJson.decodeFromString(AppState.serializer(), json).regions.platforms.getValue(platform)
    }

    private fun PlatformRegion.asState() = AppState(regions = Regions(platforms = mapOf(platform to this)), timestamp = 1_200L)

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
        assertFalse("the request marker is never persisted", json.contains("evaluationRequested"))
    }

    @Test
    fun `a restored offer with no evaluation asks once on its first card frame, then only hands the address over`() {
        val back = restored(region(pending("H1", PickupLeg(null))))
        val crashedInstance = back.presentedOffer()!!.instanceKey
        assertFalse("its request died with the process", back.presentedOffer()!!.evaluationRequested)

        val (first, fx1) = step(back, frame(31_000L, "H1", PickupLeg(null)))
        val retry = fx1.filterIsInstance<AppEffect.EvaluateOffer>().single()
        assertTrue(retry.recoveryRetry)
        assertFalse(retry.addressRefresh)
        assertEquals("the same presentation asks", crashedInstance, retry.instanceKey)
        assertEquals(PickupLeg(null), retry.pickupLeg)
        assertFalse("no second receive", fx1.any { it is AppEffect.LogEvent })
        assertFalse(fx1.any { it is AppEffect.CancelOfferNotification })
        assertEquals(1_000L, first.presentedOffer()!!.presentedAt)
        assertEquals(crashedInstance, first.presentedOffer()!!.instanceKey)

        val (second, fx2) = step(first, frame(31_200L, "H1", PickupLeg(null)))
        assertTrue("a repeated frame asks nothing", fx2.none { it is AppEffect.EvaluateOffer })

        val (_, fx3) = step(second, frame(31_400L, "H1", PickupLeg(address)))
        val handOver = fx3.filterIsInstance<AppEffect.EvaluateOffer>().single()
        assertTrue("the address frame hands over to the retry waiting at the edge", handOver.addressRefresh)
        assertFalse(handOver.recoveryRetry)
    }

    @Test
    fun `a first card frame after the restore that already shows the address is the retry alone, carrying it`() {
        val back = restored(region(pending("H1", PickupLeg(address))))
        assertNull("the leg is transient", back.presentedOffer()!!.offerFields.pickupLeg)
        val (_, fx) = step(back, frame(31_000L, "H1", PickupLeg(address)))
        val request = fx.filterIsInstance<AppEffect.EvaluateOffer>().single()
        assertTrue(request.recoveryRetry)
        assertFalse(request.addressRefresh)
        assertEquals(address, request.pickupLeg?.address)
    }

    @Test
    fun `the retry's result lands on the restored presentation and speaks once, keeping the speak-once marker`() {
        val (asked, _) = step(restored(region(pending("H1", PickupLeg(null)))), frame(31_000L, "H1", PickupLeg(null)))
        val key = asked.presentedOffer()!!.instanceKey
        val (landed, fx) = step(asked, loopback(32_000L, "H1", key))
        assertNotNull(landed.presentedOffer()!!.evaluation)
        assertEquals(1, fx.count { it is AppEffect.SpeakOffer })
        assertEquals(1, fx.count { it is AppEffect.PostOfferChat })

        // A variant's re-evaluation was in flight at the crash: the presentation already spoke, so its retry does not.
        val spoken = restored(region(pending("H1", PickupLeg(null), firstEvalLandedAt = 1_500L)))
        val (askedAgain, _) = step(spoken, frame(31_000L, "H1", PickupLeg(null)))
        val (_, fxAgain) = step(askedAgain, loopback(32_000L, "H1", key))
        assertTrue(fxAgain.none { it is AppEffect.SpeakOffer || it is AppEffect.PostOfferChat })
        assertEquals(1, fxAgain.count { it is AppEffect.PostOfferNotification })
    }

    @Test
    fun `a restored whole-trip offer with no evaluation retries on its parsed miles`() {
        val (_, fx) = step(restored(region(pending("H1", null))), frame(31_000L, "H1", null))
        val retry = fx.filterIsInstance<AppEffect.EvaluateOffer>().single()
        assertTrue(retry.recoveryRetry)
        assertNull("no leg: the edge evaluates at once on the parsed miles", retry.pickupLeg)
    }

    @Test
    fun `a restored offer that has its evaluation does not ask again`() {
        // Evaluated before the snapshot.
        val evaluated = restored(region(pending("H1", PickupLeg(address), evaluation = evaluation(), firstEvalLandedAt = 1_500L)))
        val (_, fx1) = step(evaluated, frame(31_000L, "H1", PickupLeg(address)))
        assertTrue(fx1.none { it is AppEffect.EvaluateOffer && !it.addressRefresh })

        // Evaluated by a result the journal tail replays over the snapshot, before the hygiene runs.
        val snapshot = snapshotted(region(pending("H1", PickupLeg(address))))
        val (replayed, _) = step(snapshot, loopback(1_100L, "H1", snapshot.presentedOffer()!!.instanceKey))
        val back = replayed.asState().recoveryHygiene(nowMs = 30_000L).regions.platforms.getValue(platform)
        assertNotNull(back.presentedOffer()!!.evaluation)
        val (_, fx2) = step(back, frame(31_000L, "H1", PickupLeg(address)))
        assertTrue(fx2.none { it is AppEffect.EvaluateOffer && !it.addressRefresh })

        // A live whole-trip offer never retries on a same-hash frame.
        val (_, fx3) = step(region(pending("H1", null)), frame(1_300L, "H1", null))
        assertTrue(fx3.none { it is AppEffect.EvaluateOffer })
    }

    @Test
    fun `the diff reads parsed data only, so an empty decision set changes nothing`() {
        val prev = region(pending("H1", PickupLeg(null)))
        val next = region(pending("H1", PickupLeg(address)))
        val fx = effectMap.diffOfferLifecycle(prev, next, frame(1_300L, "H1", PickupLeg(address)), "sess-1", RegionDecisions.NONE)
        assertEquals(1, fx.count { it is AppEffect.EvaluateOffer && it.addressRefresh })
    }
}
