package cloud.trotter.log.gig.state.effects

import android.util.Log
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.core.data.location.StoreLegRepository
import cloud.trotter.log.gig.core.data.location.StoreLegSwitch
import cloud.trotter.log.gig.domain.location.GeocodeCandidate
import cloud.trotter.log.gig.domain.location.SearchBox
import cloud.trotter.log.gig.domain.location.StoreGeocoder
import cloud.trotter.log.gig.domain.location.StoreLeg
import cloud.trotter.log.gig.domain.location.StoreLegFix
import cloud.trotter.log.gig.domain.location.StoreLegLookup
import cloud.trotter.log.gig.domain.location.StoreLegOutcome
import cloud.trotter.log.gig.domain.location.StoreLegResult
import cloud.trotter.log.gig.domain.model.location.Coordinates
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import cloud.trotter.log.gig.domain.model.offer.PickupLeg
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.time.ElapsedRealtime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import timber.log.Timber

/**
 * #1729 — the delivery-leg arm of the one offer pipeline, on virtual time: one evaluation per presentation, the address
 * handed over atomically, a bounded wait, a late answer only filling the cache, the switch ending every wait, and one
 * DEBUG line per evaluation with no address in it.
 *
 * #1773: the retry after a crash restore reads the leg from the cache only, and a recovery replay runs no evaluation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreLegEvaluationsTest {

    private val address = PickupAddress.parse("300 Sample St")!!
    private val offer = ParsedOffer(offerHash = "H1", payAmount = 12.05, distanceMiles = 3.4)

    private class FakeLookup : StoreLegLookup {
        override val enabled = MutableStateFlow(true)
        override var available = true
        var answer: StoreLegResult = StoreLegResult(StoreLegOutcome.LEG, legMiles = 1.8)
        var delayMs = 0L
        var failure: Throwable? = null
        val asked = mutableListOf<PickupAddress>()
        val warmed = mutableListOf<PickupAddress>()

        override suspend fun leg(address: PickupAddress, budgetMs: Long): StoreLegResult {
            asked += address
            if (delayMs > 0) delay(delayMs)
            failure?.let { throw it }
            return answer
        }

        override fun warm(address: PickupAddress) {
            warmed += address
        }

        override suspend fun cachedLeg(address: PickupAddress): StoreLegResult =
            throw AssertionError("only the real repository answers a cache read here")
    }

    private class Lines : Timber.Tree() {
        val lines = mutableListOf<Pair<Int, String>>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines += priority to message
        }
    }

    private val lines = Lines().also { Timber.plant(it) }

    @After fun uproot() = Timber.uproot(lines)

    private val lookup = FakeLookup()
    private val trips = mutableListOf<Pair<Long, ResolvedTrip>>()

    private fun effect(leg: PickupLeg?, instance: String = "instacart:1000", refresh: Boolean = false, hash: String = "H1") =
        AppEffect.EvaluateOffer(offer.copy(offerHash = hash), hash, Platform.Instacart, leg, instance, refresh)

    private class Harness(val evaluations: StoreLegEvaluations, val distance: OfferDistance, val engine: CoroutineScope)

    private fun TestScope.harness(): Harness {
        val evaluations = StoreLegEvaluations(lookup, ElapsedRealtime { testScheduler.currentTime })
        return Harness(evaluations, OfferDistance(evaluations), CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()))
    }

    private suspend fun TestScope.send(h: Harness, effect: AppEffect.EvaluateOffer) =
        h.distance.resolve(h.engine, effect) { trips += testScheduler.currentTime to it }

    private fun retry(leg: PickupLeg) = effect(leg).copy(recoveryRetry = true)

    private val here = Coordinates(32.7512, -97.3311, accuracyMeters = 8.0, monotonicMs = 0L)

    /** Answers every request with the store; counts what left the phone. */
    private class CountingGeocoder : StoreGeocoder {
        override var available = true
        val sent = mutableListOf<String>()
        override suspend fun lookup(address: String, box: SearchBox, allowed: () -> Boolean): List<GeocodeCandidate>? {
            sent += address
            return listOf(GeocodeCandidate(32.7712, -97.3311, "300", "Sample Street"))
        }
    }

    /** The evaluations over the REAL repository (its gates, fix rule and cache), on [geocoder]. */
    private fun TestScope.real(
        geocoder: CountingGeocoder,
        fix: StoreLegFix? = StoreLegFix(here, trackingRun = 1L),
        switch: MutableStateFlow<Boolean> = MutableStateFlow(true),
    ): Harness {
        val odometer = mock<OdometerRepository> {
            on { latestSensorFix } doReturn MutableStateFlow(fix)
            on { trackingRun } doReturn 1L
        }
        val gate = mock<StoreLegSwitch> { on { enabled } doReturn switch }
        val elapsed = ElapsedRealtime { testScheduler.currentTime }
        val evaluations = StoreLegEvaluations(StoreLegRepository(geocoder, odometer, gate, elapsed, backgroundScope), elapsed)
        return Harness(evaluations, OfferDistance(evaluations), CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()))
    }

    @Test
    fun `a whole-trip offer evaluates now on its parsed miles, unpinned`() = runTest {
        val h = harness()
        send(h, effect(leg = null))
        assertEquals(1, trips.size)
        assertEquals(offer, trips.single().second.offer)
        assertNull(trips.single().second.instanceKey)
        assertTrue(lookup.asked.isEmpty())
        assertTrue("no store-leg line for a whole-trip offer", lines.lines.isEmpty())
    }

    @Test
    fun `switch off evaluates now on the parsed miles, and drops the address hand-over`() = runTest {
        lookup.enabled.value = false
        val h = harness()
        send(h, effect(PickupLeg(null)))
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertNull(trips.single().second.instanceKey)
        send(h, effect(PickupLeg(address), refresh = true))
        advanceUntilIdle()
        assertEquals("no second evaluation", 1, trips.size)
        assertTrue("nothing leaves the phone", lookup.asked.isEmpty() && lookup.warmed.isEmpty())
        assertTrue(lines.lines.single().second.startsWith("outcome=OFF"))
    }

    @Test
    fun `no geocoder evaluates now on the parsed miles`() = runTest {
        lookup.available = false
        val h = harness()
        send(h, effect(PickupLeg(address)))
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertTrue(lines.lines.single().second.startsWith("outcome=NO_GEOCODER"))
    }

    @Test
    fun `an address on the first frame evaluates once on batch plus leg, pinned to its presentation`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(address)))
        assertTrue("the delayed path never evaluates in the queue turn", trips.isEmpty())
        assertEquals(1, h.evaluations.waiting)
        runCurrent()
        assertEquals(5.2, trips.single().second.offer.distanceMiles!!, 1e-9)
        assertEquals("instacart:1000", trips.single().second.instanceKey)
        assertEquals(0, h.evaluations.waiting)
        h.engine.cancel()
    }

    @Test
    fun `an address handed over before the job starts is used, with no second evaluation`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null)))
        send(h, effect(PickupLeg(address), refresh = true))
        advanceUntilIdle()
        assertEquals(1, trips.size)
        assertEquals(5.2, trips.single().second.offer.distanceMiles!!, 1e-9)
        assertEquals(listOf(address), lookup.asked)
        assertTrue(lookup.warmed.isEmpty())
    }

    @Test
    fun `an address inside the wait is used, and evaluation follows it at once`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null)))
        advanceTimeBy(300)
        send(h, effect(PickupLeg(address), refresh = true))
        runCurrent()
        assertEquals(1, trips.size)
        assertEquals(300L, trips.single().first)
        assertEquals(5.2, trips.single().second.offer.distanceMiles!!, 1e-9)
    }

    @Test
    fun `no address within the wait evaluates once on the parsed miles at the bound`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null)))
        advanceUntilIdle()
        assertEquals(1, trips.size)
        assertEquals(1_200L, trips.single().first)
        assertEquals(offer, trips.single().second.offer)
        assertEquals("instacart:1000", trips.single().second.instanceKey)
        assertTrue(lines.lines.single().second.startsWith("outcome=NO_ADDRESS"))
    }

    @Test
    fun `two titled pins report an ambiguous address and send nothing`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null, ambiguous = true)))
        advanceUntilIdle()
        assertEquals(offer, trips.single().second.offer)
        assertTrue(lookup.asked.isEmpty())
        assertTrue(lines.lines.single().second.startsWith("outcome=AMBIGUOUS_ADDRESS"))
    }

    @Test
    fun `an address after the bound only warms the cache`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null)))
        advanceTimeBy(1_201)
        send(h, effect(PickupLeg(address), refresh = true))
        advanceUntilIdle()
        assertEquals("exactly one evaluation, on the parsed miles", listOf(offer), trips.map { it.second.offer })
        assertEquals(listOf(address), lookup.warmed)
        assertTrue(lines.lines.any { it.second.startsWith("outcome=LATE_ADDRESS") })
    }

    @Test
    fun `an address at the timeout boundary is used by exactly one side`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null)))
        advanceTimeBy(1_200)
        send(h, effect(PickupLeg(address), refresh = true))
        advanceUntilIdle()
        assertEquals("one evaluation whichever side won", 1, trips.size)
        val usedIt = trips.single().second.offer.distanceMiles == 5.2
        assertEquals("the address either reached the evaluation or only the cache, never both", usedIt, lookup.warmed.isEmpty())
    }

    @Test
    fun `a lookup that ignores its budget is cut off by the guard and evaluates on the parsed miles`() = runTest {
        lookup.delayMs = 10_000
        val h = harness()
        send(h, effect(PickupLeg(address)))
        advanceUntilIdle()
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertEquals(StoreLeg.LOOKUP_BUDGET_MS + StoreLeg.LOOKUP_GUARD_MS, trips.single().first)
        assertTrue(lines.lines.single().second.startsWith("outcome=TIMEOUT"))
    }

    @Test
    fun `the same batch reopened inside the wait is two presentations, each answered once on its own`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null), instance = "instacart:1000"))
        advanceTimeBy(400)
        send(h, effect(PickupLeg(null), instance = "instacart:1400"))
        send(h, effect(PickupLeg(address), instance = "instacart:1400", refresh = true))
        advanceUntilIdle()
        assertEquals(2, trips.size)
        val byInstance = trips.associate { it.second.instanceKey to it.second.offer.distanceMiles }
        assertEquals(3.4, byInstance.getValue("instacart:1000")!!, 1e-9)
        assertEquals(5.2, byInstance.getValue("instacart:1400")!!, 1e-9)
    }

    @Test
    fun `turning the switch off during the address wait evaluates at once on the parsed miles`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null)))
        advanceTimeBy(200)
        lookup.enabled.value = false
        runCurrent()
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertTrue(trips.single().first < 1_200L)
        assertTrue(lookup.asked.isEmpty())
    }

    @Test
    fun `turning the switch off during the lookup evaluates at once on the parsed miles`() = runTest {
        lookup.delayMs = 2_000
        val h = harness()
        send(h, effect(PickupLeg(address)))
        advanceTimeBy(500)
        lookup.enabled.value = false
        runCurrent()
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertEquals(500L, trips.single().first)
    }

    @Test
    fun `engine shutdown cancels a waiting evaluation`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(null)))
        runCurrent()
        assertEquals(1, h.evaluations.waiting)
        h.engine.cancel()
        advanceUntilIdle()
        assertTrue(trips.isEmpty())
        assertEquals(0, h.evaluations.waiting)
    }

    @Test
    fun `a shutdown before the job ever runs still removes its record`() = runTest {
        val h = harness()
        send(h, effect(PickupLeg(address)))
        assertEquals(1, h.evaluations.waiting)
        h.engine.cancel()
        runCurrent()
        assertTrue(trips.isEmpty())
        assertEquals(0, h.evaluations.waiting)
    }

    @Test
    fun `the real lookup's own outcome wins - no fix reads NO_FIX, not TIMEOUT`() = runTest {
        val geocoder = object : StoreGeocoder {
            override val available = true
            override suspend fun lookup(address: String, box: SearchBox, allowed: () -> Boolean): List<GeocodeCandidate>? =
                throw AssertionError("no fix: nothing may be sent")
        }
        val odometer = mock<OdometerRepository> {
            on { latestSensorFix } doReturn MutableStateFlow<StoreLegFix?>(null)
            on { trackingRun } doReturn 1L
        }
        val switch = mock<StoreLegSwitch> { on { enabled } doReturn MutableStateFlow(true) }
        val elapsed = ElapsedRealtime { testScheduler.currentTime }
        val real = StoreLegRepository(geocoder, odometer, switch, elapsed, backgroundScope)
        val evaluations = StoreLegEvaluations(real, elapsed)
        val engine = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        OfferDistance(evaluations).resolve(engine, effect(PickupLeg(address))) { trips += testScheduler.currentTime to it }
        advanceUntilIdle()
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertEquals(StoreLeg.LOOKUP_BUDGET_MS, trips.single().first)
        assertTrue(lines.lines.single().second.startsWith("outcome=NO_FIX"))
        engine.cancel()
    }

    @Test
    fun `a failing lookup evaluates on the parsed miles and never throws, and no line carries the address`() = runTest {
        lookup.failure = IllegalStateException("provider said 300 Sample St at 32.7512,-97.3311")
        val h = harness()
        send(h, effect(PickupLeg(address)))
        advanceUntilIdle()
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertTrue(lines.lines.any { it.second.startsWith("outcome=FAILED") })
        for ((priority, line) in lines.lines) {
            assertEquals("DEBUG only: $line", Log.DEBUG, priority)
            assertFalse(line, line.contains("Sample") || line.contains("32.75") || line.contains("97.33"))
        }
    }

    @Test
    fun `the evaluation line carries the outcome, miles and counts`() = runTest {
        lookup.answer = StoreLegResult(
            StoreLegOutcome.LEG, legMiles = 1.8, results = 3, inBox = 2, houseMatch = 1, streetMatch = 1,
            fixAgeMs = 4_000L, fixAccuracyMeters = 8.4,
        )
        val h = harness()
        send(h, effect(PickupLeg(address)))
        advanceUntilIdle()
        assertEquals(
            "outcome=LEG batch=3.4 leg=1.8 total=5.2 results=3 inBox=2 houseMatch=1 streetMatch=1 fixAgeS=4 fixAccM=8 waitedMs=0",
            lines.lines.single().second,
        )
    }

    @Test
    fun `a recovery replay runs no evaluation, whatever the basis`() = runTest {
        val h = harness()
        h.distance.resolve(h.engine, effect(leg = null), recovering = true) { trips += testScheduler.currentTime to it }
        h.distance.resolve(h.engine, effect(PickupLeg(address)), recovering = true) { trips += testScheduler.currentTime to it }
        advanceUntilIdle()
        assertTrue(trips.isEmpty())
        assertEquals(0, h.evaluations.waiting)
        assertTrue(lookup.asked.isEmpty())
        h.engine.cancel()
    }

    @Test
    fun `recoveryUsesCachedLegOrParsedMiles - a cached leg is used and nothing is sent for the retry`() = runTest {
        val geocoder = CountingGeocoder()
        val h = real(geocoder)
        // An earlier batch from this store, after the restart, filled the cache.
        send(h, effect(PickupLeg(address), instance = "instacart:500"))
        advanceUntilIdle()
        assertEquals(1, geocoder.sent.size)
        trips.clear()

        send(h, retry(PickupLeg(address)))
        advanceUntilIdle()
        assertEquals(1, trips.size)
        assertEquals(5.2, trips.single().second.offer.distanceMiles!!, 1e-9)
        assertEquals("pinned to the restored presentation", "instacart:1000", trips.single().second.instanceKey)
        assertEquals("the retry sent nothing", 1, geocoder.sent.size)
        assertTrue(lines.lines.last().second.startsWith("outcome=CACHED"))
        h.engine.cancel()
    }

    @Test
    fun `recoveryUsesCachedLegOrParsedMiles - nothing cached evaluates on the parsed miles after the address hand-over`() = runTest {
        val geocoder = CountingGeocoder()
        val h = real(geocoder)
        send(h, retry(PickupLeg(null)))
        runCurrent()
        assertTrue("the retry waits for the address like any request", trips.isEmpty())
        send(h, effect(PickupLeg(address), refresh = true))
        runCurrent()
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertEquals("instacart:1000", trips.single().second.instanceKey)
        assertTrue("no lookup leaves the phone", geocoder.sent.isEmpty())
        assertTrue(lines.lines.single().second.startsWith("outcome=NOT_CACHED"))
        advanceUntilIdle()
        assertEquals(1, trips.size)
        assertTrue(geocoder.sent.isEmpty())
        h.engine.cancel()
    }

    @Test
    fun `recoveryUsesCachedLegOrParsedMiles - no usable fix evaluates on the parsed miles without waiting for one`() = runTest {
        val geocoder = CountingGeocoder()
        val h = real(geocoder, fix = null)
        send(h, retry(PickupLeg(address)))
        runCurrent()
        assertEquals(listOf(offer), trips.map { it.second.offer })
        assertTrue(geocoder.sent.isEmpty())
        assertTrue(lines.lines.single().second.startsWith("outcome=NO_FIX"))
        h.engine.cancel()
    }

    @Test
    fun `recoveryUsesCachedLegOrParsedMiles - switch off or no geocoder evaluates now on the parsed miles`() = runTest {
        val off = CountingGeocoder()
        send(real(off, switch = MutableStateFlow(false)), retry(PickupLeg(address)))
        val none = CountingGeocoder().apply { available = false }
        send(real(none), retry(PickupLeg(address)))
        assertEquals(listOf(offer, offer), trips.map { it.second.offer })
        assertTrue(off.sent.isEmpty() && none.sent.isEmpty())
        assertEquals(listOf("OFF", "NO_GEOCODER"), lines.lines.map { it.second.substringAfter("outcome=").substringBefore(' ') })
    }
}
