package cloud.trotter.log.gig.core.data.location

import android.util.Log
import cloud.trotter.log.gig.domain.location.GeocodeCandidate
import cloud.trotter.log.gig.domain.location.SearchBox
import cloud.trotter.log.gig.domain.location.StoreGeocoder
import cloud.trotter.log.gig.domain.location.StoreLeg
import cloud.trotter.log.gig.domain.location.StoreLegFix
import cloud.trotter.log.gig.domain.location.StoreLegOutcome
import cloud.trotter.log.gig.domain.model.location.Coordinates
import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import cloud.trotter.log.gig.domain.time.ElapsedRealtime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import timber.log.Timber

/**
 * #1729 — the store distance lookup's edge: the switch gate (checked again before dispatch), the odometer's own fix,
 * the rounded search area, the in-memory cache (positive by address inside the current area, negative by address and
 * cell, failures never), shared in-flight requests, a lookup past the budget that still fills the cache, and logs
 * that never carry an address or a coordinate.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreLegRepositoryTest {

    private val address = PickupAddress.parse("300 Sample St")!!
    private val here = Coordinates(32.7512, -97.3311, accuracyMeters = 8.0, monotonicMs = 0L)
    private val store = GeocodeCandidate(32.7712, -97.3311, "300", "Sample Street")

    private class FakeGeocoder : StoreGeocoder {
        override var available = true
        val calls = mutableListOf<Pair<String, SearchBox>>()
        var answer: List<GeocodeCandidate>? = emptyList()
        var delayMs = 0L
        var failure: Throwable? = null

        val gates = mutableListOf<Boolean>()

        override suspend fun lookup(address: String, box: SearchBox, allowed: () -> Boolean): List<GeocodeCandidate>? {
            calls += address to box
            gates += allowed()
            if (delayMs > 0) delay(delayMs)
            failure?.let { throw it }
            return answer
        }
    }

    private class Lines : Timber.Tree() {
        val lines = mutableListOf<Pair<Int, String>>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines += priority to (message + (t?.message ?: ""))
        }
    }

    private val lines = Lines().also { Timber.plant(it) }

    @After fun uproot() = Timber.uproot(lines)

    private val geocoder = FakeGeocoder().apply { answer = listOf(store) }
    private val fix = MutableStateFlow<StoreLegFix?>(StoreLegFix(here, trackingRun = RUN))
    private val switch = MutableStateFlow(true)

    private fun TestScope.repo(): StoreLegRepository {
        val odometer = mock<OdometerRepository> {
            on { latestSensorFix } doReturn fix
            on { trackingRun } doReturn RUN
        }
        val gate = mock<StoreLegSwitch> { on { enabled } doReturn switch }
        return StoreLegRepository(geocoder, odometer, gate, ElapsedRealtime { testScheduler.currentTime }, backgroundScope)
    }

    @Test
    fun `switch off sends nothing`() = runTest {
        switch.value = false
        assertEquals(StoreLegOutcome.OFF, repo().leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertTrue(geocoder.calls.isEmpty())
    }

    @Test
    fun `no geocoder sends nothing`() = runTest {
        geocoder.available = false
        assertEquals(StoreLegOutcome.NO_GEOCODER, repo().leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertTrue(geocoder.calls.isEmpty())
    }

    @Test
    fun `no fix within the budget sends nothing`() = runTest {
        fix.value = null
        assertEquals(StoreLegOutcome.NO_FIX, repo().leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertTrue(geocoder.calls.isEmpty())
    }

    @Test
    fun `a cold start waits for the odometer's first fix inside the budget`() = runTest {
        fix.value = null
        val repo = repo()
        val result = async { repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS) }
        advanceTimeBy(800)
        fix.value = StoreLegFix(here, RUN)
        assertEquals(StoreLegOutcome.LEG, result.await().outcome)
    }

    @Test
    fun `the request carries the address and the rounded area, and the measure uses the exact fix`() = runTest {
        val result = repo().leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        assertEquals(StoreLegOutcome.LEG, result.outcome)
        val (sent, box) = geocoder.calls.single()
        assertEquals("300 Sample St", sent)
        assertEquals(StoreLeg.searchBox(here), box)
        assertEquals("the area is the rounded cell's", StoreLeg.searchBox(here.copy(latitude = 32.7799, longitude = -97.3001)), box)
        assertEquals(StoreLeg.legMiles(here, Coordinates(store.latitude, store.longitude)), result.legMiles)
        assertEquals(1, result.results)
        assertEquals(1, result.streetMatch)
    }

    @Test
    fun `the second batch from the store makes no request`() = runTest {
        val repo = repo()
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        val second = repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        assertEquals(StoreLegOutcome.CACHED, second.outcome)
        assertNotNull(second.legMiles)
        assertEquals(1, geocoder.calls.size)
    }

    @Test
    fun `a cached store outside the current area is looked up again`() = runTest {
        val repo = repo()
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        fix.value = StoreLegFix(Coordinates(40.0, -80.0, accuracyMeters = 8.0, monotonicMs = 0L), RUN)
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        assertEquals(2, geocoder.calls.size)
    }

    @Test
    fun `no match is remembered for the cell, a failure is not`() = runTest {
        geocoder.answer = listOf(store.copy(street = "Other Street"))
        val repo = repo()
        assertEquals(StoreLegOutcome.NO_MATCH, repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertEquals(StoreLegOutcome.NO_MATCH, repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertEquals("no match is cached for the cell", 1, geocoder.calls.size)
        fix.value = StoreLegFix(Coordinates(33.5, -97.3311, accuracyMeters = 8.0, monotonicMs = 0L), RUN)
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        assertEquals("another cell asks again", 2, geocoder.calls.size)

        geocoder.answer = null
        val failing = PickupAddress.parse("700 Sample St")!!
        assertEquals(StoreLegOutcome.FAILED, repo.leg(failing, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertEquals(StoreLegOutcome.FAILED, repo.leg(failing, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertEquals("a failure retries", 4, geocoder.calls.size)
    }

    @Test
    fun `lookups for one address share one request`() = runTest {
        geocoder.delayMs = 300
        val repo = repo()
        val a = async { repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS) }
        val b = async { repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS) }
        assertEquals(StoreLegOutcome.LEG, a.await().outcome)
        assertEquals(StoreLegOutcome.LEG, b.await().outcome)
        assertEquals(1, geocoder.calls.size)
    }

    @Test
    fun `a lookup past the budget times out and still fills the cache`() = runTest {
        geocoder.delayMs = 5_000
        val repo = repo()
        assertEquals(StoreLegOutcome.TIMEOUT, repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(StoreLegOutcome.CACHED, repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertEquals(1, geocoder.calls.size)
    }

    @Test
    fun `turning the switch off while waiting for a fix stops the request`() = runTest {
        fix.value = null
        val repo = repo()
        val result = async { repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS) }
        advanceTimeBy(500)
        switch.value = false
        fix.value = StoreLegFix(here, RUN)
        assertEquals(StoreLegOutcome.OFF, result.await().outcome)
        assertTrue(geocoder.calls.isEmpty())
    }

    @Test
    fun `a warm only fills the cache`() = runTest {
        val repo = repo()
        repo.warm(address)
        runCurrent()
        assertEquals(StoreLegOutcome.CACHED, repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertEquals(1, geocoder.calls.size)
    }

    @Test
    fun `no log line carries the address or a coordinate, and nothing is logged above DEBUG`() = runTest {
        geocoder.failure = java.io.IOException("lookup of 300 Sample St near 32.7512,-97.3311 failed")
        val repo = repo()
        assertEquals(StoreLegOutcome.FAILED, repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        geocoder.failure = null
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        assertTrue("vacuity: the failure was logged", lines.lines.isNotEmpty())
        for ((priority, line) in lines.lines) {
            assertTrue("above DEBUG: $line", priority <= Log.DEBUG)
            for (secret in listOf("Sample", "300 ", "32.75", "97.33", "32.77")) {
                assertFalse("'$secret' in: $line", line.contains(secret))
            }
        }
    }

    @Test
    fun `an unusable fix is not measured from`() = runTest {
        fix.value = StoreLegFix(here.copy(accuracyMeters = 250.0), RUN)
        assertNull(repo().leg(address, 100L).legMiles)
        assertTrue(geocoder.calls.isEmpty())
    }

    @Test
    fun `the geocoder is handed the live switch to read immediately before it sends`() = runTest {
        val repo = repo()
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        assertEquals("the gate handed to the geocoder is the live switch", listOf(true), geocoder.gates)
    }

    @Test
    fun `a fix from an earlier tracking run is held to the paused age limit`() = runTest {
        // Stopped at A, tracking restarted (run RUN + 1), no fix of the new run yet.
        val odometer = mock<OdometerRepository> {
            on { latestSensorFix } doReturn fix
            on { trackingRun } doReturn RUN + 1
        }
        val gate = mock<StoreLegSwitch> { on { enabled } doReturn switch }
        val repo = StoreLegRepository(geocoder, odometer, gate, ElapsedRealtime { testScheduler.currentTime }, backgroundScope)
        advanceTimeBy(StoreLeg.PAUSED_FIX_MAX_AGE_MS + 1)
        assertEquals("A is too old to stand for where the phone is", StoreLegOutcome.NO_FIX,
            repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS).outcome)
        assertTrue(geocoder.calls.isEmpty())

        val result = async { repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS) }
        advanceTimeBy(300)
        fix.value = StoreLegFix(here.copy(monotonicMs = testScheduler.currentTime), RUN + 1)
        assertEquals("a fix of the new run is used", StoreLegOutcome.LEG, result.await().outcome)
    }

    @Test
    fun `the cache read answers from the cache alone and sends nothing`() = runTest {
        val repo = repo()
        assertEquals("a cold cache", StoreLegOutcome.NOT_CACHED, repo.cachedLeg(address).outcome)
        assertTrue(geocoder.calls.isEmpty())

        val looked = repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        val cached = repo.cachedLeg(address)
        assertEquals(StoreLegOutcome.CACHED, cached.outcome)
        assertEquals(looked.legMiles, cached.legMiles)
        assertEquals("only the lookup asked", 1, geocoder.calls.size)

        fix.value = StoreLegFix(Coordinates(40.0, -80.0, accuracyMeters = 8.0, monotonicMs = 0L), RUN)
        assertEquals("a store outside the current area is not used", StoreLegOutcome.NOT_CACHED, repo.cachedLeg(address).outcome)
        assertEquals(1, geocoder.calls.size)
    }

    @Test
    fun `the cache read keeps the lookup's gates, fix rule and remembered no-match`() = runTest {
        geocoder.answer = listOf(store.copy(street = "Other Street"))
        val repo = repo()
        repo.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
        assertEquals("a remembered no-match", StoreLegOutcome.NO_MATCH, repo.cachedLeg(address).outcome)

        fix.value = null
        assertEquals(StoreLegOutcome.NO_FIX, repo.cachedLeg(address).outcome)
        switch.value = false
        assertEquals(StoreLegOutcome.OFF, repo.cachedLeg(address).outcome)
        switch.value = true
        geocoder.available = false
        assertEquals(StoreLegOutcome.NO_GEOCODER, repo.cachedLeg(address).outcome)
        assertEquals(1, geocoder.calls.size)
    }

    private companion object {
        const val RUN = 3L
    }
}
