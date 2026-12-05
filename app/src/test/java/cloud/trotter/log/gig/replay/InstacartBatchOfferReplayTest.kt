package cloud.trotter.log.gig.replay

import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.domain.evaluation.EvaluationConfig
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluator
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.offer.story.FactKind
import cloud.trotter.log.gig.domain.offer.story.OfferStories
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.SessionReplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1712 — an Instacart batch through the production rules and the real state machine, built from the fielded Shop
 * and batch detail frames (`snapshots/online/`, `snapshots/offline/`, `snapshots/batch_offer/`), re-stamped onto one
 * clock.
 *
 * - Opening a batch presents an offer and asks for its evaluation; the evaluation lands (the real [OfferEvaluator],
 *   looped back as the engine does) and the offer is spoken and posted, with the evaluator's minutes as its time.
 * - The settled frame of the same visit is the same offer: one received row, one evaluation.
 * - Back on the list with no click, the batch waits in the offer pool; the shift end records it as not taken. Accept
 *   emits no click and there is no work-edge rule yet, so nothing here accepts, creates a job or task, or moves pay.
 * - The same batch with a higher total is a new presentation: it replaces the old one and is evaluated again.
 *
 * Rule data only: no `:core:state` change and no per-platform `GraceConfig` entry. Hand-written correct behaviour,
 * never `replay == db`.
 */
class InstacartBatchOfferReplayTest {

    private fun screen(folder: String, hash: String, atMs: Long): SessionReplay.ScreenInput {
        val name = java.io.File("src/test/resources/snapshots/$folder").list().orEmpty().single { it.endsWith("__$hash.json") }
        return SessionReplay.ScreenInput(SessionReplay.loadScreenFrame("snapshots/$folder/$name", atMs))
    }

    private fun online(hash: String, atMs: Long) = screen("online", hash, atMs)
    private fun offline(hash: String, atMs: Long) = screen("offline", hash, atMs)
    private fun batch(hash: String, atMs: Long) = screen("batch_offer", hash, atMs)

    private fun instacart(step: SessionReplay.ReplayStep) = step.stateAfter.regions.platforms[Platform.Instacart]

    private fun count(steps: List<SessionReplay.ReplayStep>, type: AppEventType) = steps.sumOf { s -> s.events.count { it.type == type } }

    private fun evaluations(steps: List<SessionReplay.ReplayStep>) = steps.flatMap { it.effects }.filterIsInstance<AppEffect.EvaluateOffer>()

    /** The engine's answer to [request]: the real evaluator on the default config, looped back at [atMs]. */
    private fun evaluated(request: AppEffect.EvaluateOffer, atMs: Long): SessionReplay.RawInput {
        val evaluation = OfferEvaluator().evaluate(request.parsedOffer, EvaluationConfig().forPlatform(request.platform))
        return SessionReplay.RawInput(
            Observation.Loopback(
                timestamp = atMs,
                effect = Observation.Loopback.EFFECT_OFFER_EVALUATED,
                targetPlatform = request.platform,
                payload = ObservationPayload.EvaluationResult(
                    action = evaluation.action.name,
                    offerHash = request.offerHash,
                    evaluation = evaluation,
                ),
            ),
            atMs = atMs,
        )
    }

    @Test
    fun `an opened batch is evaluated, spoken, pooled on the way back to the list, and not taken at shift end`() {
        val opened = listOf(
            online(LOOKING_FOR_BATCHES, T0),
            online(ONE_BATCH_LISTED, T0 + 30_000),
            batch(BATCH1_FIRST, T0 + 40_000),
            batch(BATCH1_SETTLED, T0 + 40_246),
        )
        val presented = SessionReplay.reduceMixed(opened)
        val request = evaluations(presented).filterNot { it.addressRefresh }.singleOrNull()
            ?: throw AssertionError("one evaluation for one batch visit, got ${evaluations(presented).size}")
        // #1729: the settled frame first shows the store's address, so the same visit hands it to the evaluation
        // waiting at the edge: one address hand-over, which the engine never evaluates on its own.
        val handOver = evaluations(presented).filter { it.addressRefresh }.singleOrNull()
            ?: throw AssertionError("one address hand-over for the settled frame")
        assertEquals(request.offerHash, handOver.offerHash)
        assertEquals(request.instanceKey, handOver.instanceKey)
        assertNull("the first frame draws no address yet", request.pickupLeg?.address)
        assertEquals("300 Sample St", handOver.pickupLeg?.address?.value)
        assertEquals(Platform.Instacart, request.platform)
        assertEquals(12.05, request.parsedOffer.payAmount!!, 0.0)
        assertNull("the batch carries no platform time", request.parsedOffer.timeToCompleteMinutes)
        assertEquals("one received row for the two frames of one visit", 1, count(presented, AppEventType.OFFER_RECEIVED))
        assertNotNull("the batch is presented", instacart(presented.last())?.presentedOffer())

        val inputs = opened + evaluated(request, T0 + 40_400) + online(BACK_ON_LIST, T0 + 47_000)
        val steps = SessionReplay.reduceMixed(inputs)
        val effects = steps.flatMap { it.effects }
        val spoken = effects.filterIsInstance<AppEffect.SpeakOffer>().singleOrNull()
            ?: throw AssertionError("the landed evaluation is spoken once")
        assertEquals(Platform.Instacart, spoken.platform)
        assertEquals(1, effects.filterIsInstance<AppEffect.PostOfferNotification>().count { !it.refreshOnly })
        val evaluation = spoken.pending.evaluation ?: throw AssertionError("the spoken offer carries its evaluation")
        assertTrue("the evaluator's minutes are the offer's time", evaluation.estimatedTimeMinutes > 0.0)
        val story = OfferStories.build(spoken.pending, job = null, config = EvaluationConfig(), platform = Platform.Instacart)
        assertTrue("the story's minutes come from the evaluation, nothing is missing: ${story.missing}", story.missing.isEmpty())
        assertNotNull("the story shows minutes", story.facts.single { it.kind == FactKind.MINUTES }.value)
        assertNotNull("the story shows an hourly rate", story.facts.single { it.kind == FactKind.PER_HOUR }.value)

        val back = instacart(steps.last()) ?: throw AssertionError("no Instacart region")
        assertNull("no offer is on screen back on the list", back.presentedOffer())
        assertEquals("the batch waits in the offer pool", 1, back.offerPool.size)

        val ended = foldThenGrace(inputs + offline(OFFLINE_HOME, T0 + 600_000))
        assertEquals(1, count(ended, AppEventType.DASH_START))
        assertEquals(1, count(ended, AppEventType.DASH_STOP))
        assertEquals("the pooled batch is not taken at shift end", 1, count(ended, AppEventType.OFFER_NOT_TAKEN))
        for (type in listOf(AppEventType.OFFER_ACCEPTED, AppEventType.OFFER_DECLINED, AppEventType.PICKUP_NAV_STARTED,
            AppEventType.PICKUP_ARRIVED, AppEventType.PICKUP_CONFIRMED, AppEventType.DELIVERY_NAV_STARTED,
            AppEventType.DELIVERY_ARRIVED, AppEventType.DELIVERY_CONFIRMED, AppEventType.DELIVERY_COMPLETED)) {
            assertEquals(type.name, 0, count(ended, type))
        }
        ended.forEach { step ->
            val region = instacart(step)
            assertNull("no job from an unclicked batch", region?.activeJob)
            assertNull("no shift pay from a batch offer", region?.session?.runningEarnings)
        }
        assertTrue("no shop-rate or arrival work from an unaccepted batch", ended.flatMap { it.effects }.none {
            it is AppEffect.RecordShopRate || it is AppEffect.EvaluateArrival || it is AppEffect.RecordItemsPerUnitRatio
        })
    }

    @Test
    fun `a higher total on the same batch replaces the offer and evaluates it again`() {
        val first = batch(BATCH2_SETTLED, T0 + 10_000)
        val raised = SessionReplay.ScreenInput(SessionReplay.withText(first.frame, "\$22.37", "\$24.37").copy(capturedAtMs = T0 + 20_000))
        val steps = SessionReplay.reduceMixed(listOf(online(LOOKING_FOR_BATCHES, T0), first, raised))
        val requests = evaluations(steps)
        assertTrue("no address hand-over: each frame is a new presentation", requests.none { it.addressRefresh })
        assertEquals("two evaluations, one per total", listOf(22.37, 24.37), requests.map { it.parsedOffer.payAmount })
        assertNotEquals(requests[0].offerHash, requests[1].offerHash)
        assertEquals("the raised batch is a new presentation", 2, count(steps, AppEventType.OFFER_RECEIVED))
        assertTrue("the old heads-up is withdrawn", steps.last().effects.any {
            it is AppEffect.CancelOfferNotification && it.offerHash == requests[0].offerHash
        })
        assertEquals(24.37, instacart(steps.last())?.presentedOffer()?.offerFields?.parsedOffer?.payAmount!!, 0.0)
    }

    /** Folds [inputs], then the GRACE_COMMIT wake just past whatever end the last step left pending. */
    private fun foldThenGrace(inputs: List<SessionReplay.ReplayInput>): List<SessionReplay.ReplayStep> {
        val steps = SessionReplay.reduceMixed(inputs)
        val pending = instacart(steps.last())?.pendingDestructive
            ?: throw AssertionError("the offline home must arm the graced shift end")
        return SessionReplay.reduceMixed(inputs + SessionReplay.graceCommit(pending.deadline + 1, Platform.Instacart))
    }

    private companion object {
        const val T0 = 1_795_000_000_000L

        const val LOOKING_FOR_BATCHES = "f09216"
        const val ONE_BATCH_LISTED = "0c64a6"
        const val BACK_ON_LIST = "e9281c"
        const val OFFLINE_HOME = "acac52"
        const val BATCH1_FIRST = "108b17"
        const val BATCH1_SETTLED = "e9fe03"
        const val BATCH2_SETTLED = "f49cfd"
    }
}
