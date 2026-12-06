package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.DecisionSink
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.OfferScope
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OfferIntent
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.TaskSubFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1776: a TOTAL card's stated drop count sizes the job's drop placeholders when it exceeds the card's order rows.
 * A two-customer shop at one store (`Shop for 2 orders`, `Multiple dropoffs (2 stops)`) parses as one order row
 * with `dropoffCount = 2`; one placeholder let the first drop finish the job, so the next add-on minted a fresh one.
 */
class CardDropCountMintTest {
    private val stepper = PlatformRegionStepper()
    private val base = PlatformRegion(
        platform = Platform.DoorDash, mode = Mode.Online, session = Session("dash", startedAt = 0L), mintCounter = 10L,
    )

    private fun order(i: Int, store: String) = ParsedOrder(i, OrderType.SHOP_FOR_ITEMS, store, 19, false, emptySet())

    private val twoOrderShop = ParsedOffer(
        offerHash = "shop", quoteBasis = OfferQuoteBasis.TOTAL, offerScope = OfferScope.STANDALONE,
        payAmount = 21.65, distanceMiles = 10.2, dropoffCount = 2, orders = listOf(order(0, "Target")),
    )

    private fun pending(parsed: ParsedOffer) = PendingOffer(
        offerHash = parsed.offerHash, offerFields = ParsedFields.OfferFields(parsedOffer = parsed),
        presentedAt = 800L, returnFlow = Flow.Idle,
        lastClickIntent = OfferIntent.ACCEPT, acceptClickAt = 900L, acceptedAt = 900L,
    )

    private fun frame(t: Long) = Observation.Screen(
        timestamp = t, captureId = null, ruleId = "doordash.screen.synthetic", metadata = ReplayMetadata.EMPTY,
        flow = Flow.TaskPickupNavigation, modeHint = Mode.Online,
        parsed = ParsedFields.TaskFields(
            phase = TaskPhase.PICKUP, subFlow = TaskSubFlow.NAVIGATION, storeName = "Target",
        ),
    )

    private fun accept(region: PlatformRegion, parsed: ParsedOffer, at: Long) = stepper.consumeAcceptIntoJob(
        DecisionSink(), region, frame(at), stepper.acceptInputsFromPending(pending(parsed), acceptedAt = at),
    )

    private fun minted() = accept(base, twoOrderShop, at = 1_000L)

    /** The minted job after its pickup is confirmed and the first [delivered] drops are finished with arrival. */
    private fun afterDrops(delivered: Int): PlatformRegion {
        val region = minted()
        val job = requireNotNull(region.activeJob)
        val pickup = job.tasks.single { it.phase == TaskPhase.PICKUP }.copy(
            storeName = "Target", customerNameHash = "c1", arrivedAt = 1_100L, completedAt = 1_200L, confirmedAt = 1_200L,
        )
        val drops = job.tasks.filter { it.phase == TaskPhase.DROPOFF }.take(delivered).mapIndexed { i, d ->
            d.copy(customerNameHash = "c${i + 1}", storeName = "Target", arrivedAt = 1_300L + 200L * i,
                completedAt = 1_400L + 200L * i)
        }
        val finished = (listOf(pickup) + drops).associateBy(Task::taskId)
        return region.copy(
            activeJob = job.copy(tasks = job.tasks.map { finished[it.taskId] ?: it }),
            recentTasks = listOf(pickup) + drops,
        )
    }

    private val addOn = ParsedOffer(
        offerHash = "addon", quoteBasis = OfferQuoteBasis.INCREMENTAL, offerScope = OfferScope.ADD_ON,
        payAmount = 6.0, distanceMiles = 2.0, stopCount = 2,
        orders = listOf(order(0, "Target"), order(1, "Applebee's")),
    )

    @Test
    fun `a TOTAL card's stated drops mint one placeholder per drop beside one pickup`() {
        val region = minted()
        val job = requireNotNull(region.activeJob)
        assertEquals(2, job.tasks.count { it.phase == TaskPhase.DROPOFF && it.mintedByOfferHash == "shop" })
        assertEquals(listOf("Target"), job.tasks.filter { it.phase == TaskPhase.PICKUP }.map { it.expectedStoreHint })
        assertEquals(10L + 1 + 2 + 1, region.mintCounter)
    }

    @Test
    fun `the first drop leaves the job open and an add-on joins it`() {
        val region = afterDrops(delivered = 1)
        val job = requireNotNull(region.activeJob)
        assertFalse(isJobPhysicallyComplete(job, region.recentTasks, justRetired = null))
        assertFalse(startsNewJob(region))
        // The same finished drop on a one-placeholder job (the pre-#1776 count) would have closed it.
        val oneSlot = job.copy(
            tasks = job.tasks.filterNot { it.phase == TaskPhase.DROPOFF && it.customerNameHash == null },
        )
        assertTrue(isJobPhysicallyComplete(oneSlot, region.recentTasks, justRetired = null))

        val after = requireNotNull(accept(region, addOn, at = 1_500L).activeJob)
        assertEquals(job.jobId, after.jobId)
        assertEquals(listOf("shop", "addon"), after.acceptedOffers.map { it.offerHash })
    }

    @Test
    fun `both drops finished close the job as before`() {
        val region = afterDrops(delivered = 2)
        val job = requireNotNull(region.activeJob)
        assertTrue(isJobPhysicallyComplete(job, region.recentTasks, justRetired = null))
        assertTrue(startsNewJob(region))
        val after = requireNotNull(accept(region, addOn, at = 1_900L).activeJob)
        assertNotEquals(job.jobId, after.jobId)
        assertEquals(listOf("addon"), after.acceptedOffers.map { it.offerHash })
    }

    @Test
    fun `the store count wins when larger and an out-of-range or INCREMENTAL stated count is ignored`() {
        fun drops(parsed: ParsedOffer) =
            stepper.acceptInputsFromPending(pending(parsed), acceptedAt = 900L).dropoffCount
        val twoStores = twoOrderShop.copy(dropoffCount = 1, orders = listOf(order(0, "Target"), order(1, "H-E-B")))
        assertEquals(2, drops(twoStores))
        val job = requireNotNull(accept(base, twoStores, at = 1_000L).activeJob)
        assertEquals(2, job.tasks.count { it.phase == TaskPhase.DROPOFF })
        assertEquals(1, drops(twoOrderShop.copy(dropoffCount = 99)))
        assertEquals(1, drops(twoOrderShop.copy(dropoffCount = 0)))
        assertEquals(1, drops(twoOrderShop.copy(dropoffCount = null)))
        assertEquals(1, drops(twoOrderShop.copy(quoteBasis = OfferQuoteBasis.INCREMENTAL)))
    }
}
