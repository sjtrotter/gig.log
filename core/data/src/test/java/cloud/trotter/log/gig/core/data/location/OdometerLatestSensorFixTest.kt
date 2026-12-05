package cloud.trotter.log.gig.core.data.location

import cloud.trotter.log.gig.core.datastore.odometer.OdometerLocalDataSource
import cloud.trotter.log.gig.core.location.LocationDataSource
import cloud.trotter.log.gig.domain.location.StoreLegFix
import cloud.trotter.log.gig.domain.model.location.Coordinates
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/**
 * #1729 — the store distance lookup measures from the newest accurate raw fix, kept apart from the mileage reference:
 * a jitter fix the gate ignores still moves it, an inaccurate one does not, and stopping the odometer keeps it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OdometerLatestSensorFixTest {

    private val updates = MutableSharedFlow<Coordinates>(extraBufferCapacity = 64)
    private val location: LocationDataSource = mock { on { locationUpdates } doReturn updates }
    private val local: OdometerLocalDataSource = mock {
        on { totalMetersFlow } doReturn flowOf(0.0)
        on { currentSessionIdFlow } doReturn flowOf(null)
        on { sessionAnchorFlow(any()) } doReturn flowOf(null)
    }

    @Test
    fun `the newest accurate fix is kept apart from the mileage reference, stamped with its tracking run`() = runTest {
        val repo = OdometerRepository(local, location, UnconfinedTestDispatcher(testScheduler))
        assertNull(repo.latestSensorFix.value)
        assertNull("not tracking", repo.trackingRun)
        repo.startTracking()
        val run = repo.trackingRun
        assertNotNull(run)

        val first = Coordinates(32.0, -97.0, accuracyMeters = 10.0, monotonicMs = 1_000L)
        updates.emit(first)
        assertEquals(StoreLegFix(first, run!!), repo.latestSensorFix.value)

        // 1 m away: under the jitter floor, the gate ignores it, but it is where the phone is.
        val jitter = Coordinates(32.000009, -97.0, accuracyMeters = 10.0, monotonicMs = 6_000L)
        updates.emit(jitter)
        assertEquals(jitter, repo.latestSensorFix.value?.coordinates)

        updates.emit(Coordinates(32.1, -97.0, accuracyMeters = 250.0, monotonicMs = 9_000L))
        assertEquals("an inaccurate fix never measures", jitter, repo.latestSensorFix.value?.coordinates)
        updates.emit(Coordinates(32.1, -97.0, accuracyMeters = null, monotonicMs = 9_500L))
        assertEquals("a fix without an accuracy never measures", jitter, repo.latestSensorFix.value?.coordinates)

        repo.stopTracking()
        assertNull(repo.trackingRun)
        assertEquals("stopping keeps it; the lookup judges its run and age", StoreLegFix(jitter, run), repo.latestSensorFix.value)

        // Restarted: a new run, so the kept fix is an earlier run's until a new one arrives.
        repo.startTracking()
        val next = repo.trackingRun!!
        assertTrue("a new run", next > run)
        assertEquals(run, repo.latestSensorFix.value?.trackingRun)
        val fresh = Coordinates(32.2, -97.0, accuracyMeters = 10.0, monotonicMs = 20_000L)
        updates.emit(fresh)
        assertEquals(StoreLegFix(fresh, next), repo.latestSensorFix.value)
    }
}
