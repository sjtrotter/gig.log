package cloud.trotter.log.gig.state.odometer

import android.util.Log
import cloud.trotter.log.gig.core.datastore.odometer.OdometerLocalDataSource
import cloud.trotter.log.gig.core.state.OdometerDemand
import cloud.trotter.log.gig.test.util.RecordingTree
import cloud.trotter.log.gig.test.util.ReplayEdges
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber

/**
 * #917: [OdometerRecorder] is the odometer's one control path. It arbitrates concurrent shifts from the installed
 * state's demand (#438 B5: GPS on while any live shift moves, paused while all are parked, off with none), keeps each
 * shift's own anchor, and restores a relaunch's anchors from storage before GPS runs, never inventing one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OdometerRecorderTest {

    private val tree = RecordingTree()

    @Before
    fun plant() = Timber.plant(tree)

    @After
    fun uproot() = Timber.uproot(tree)

    @Test
    fun `arbitratesConcurrentSessions`() = runTest {
        val rig = OdometerTestRig(this)
        rig.install("A")
        assertNotNull("A's start runs GPS", rig.repo.trackingRun)
        assertEquals(0.0, rig.repo.sessionAnchorMeters("A")!!, 0.0)
        rig.fix(0.0, 0L)
        rig.fix(100.0, 10_000L)
        rig.fix(200.0, 20_000L)

        rig.install("A", "B")
        assertEquals("a second start keeps the first anchor", 0.0, rig.repo.sessionAnchorMeters("A")!!, 0.0)
        assertEquals("…and anchors itself at the total", 200.0, rig.repo.sessionAnchorMeters("B")!!, 0.5)

        rig.install("B")
        assertNotNull("one shift ending keeps GPS running for the other", rig.repo.trackingRun)

        rig.install("B", tracking = false)
        assertNull("every live shift parked pauses GPS", rig.repo.trackingRun)

        rig.install("B", tracking = true)
        assertNotNull("a departure resumes it", rig.repo.trackingRun)

        rig.install()
        assertNull("the last shift ending stops it", rig.repo.trackingRun)
        assertEquals(
            listOf("track true", "track true", "track true", "track false", "track true", "shutDown"),
            rig.gps.calls,
        )
        assertEquals("an end never moves an anchor", 200.0, rig.repo.sessionAnchorMeters("B")!!, 0.5)
    }

    @Test
    fun `a repeated demand is not applied twice`() = runTest {
        val rig = OdometerTestRig(this)
        rig.install("A")
        rig.install("A")
        rig.install("A")
        assertEquals(listOf("track true"), rig.gps.calls)
        assertEquals(1, tree.records.count { it.priority == Log.INFO && it.message.startsWith("Odometer start") })
        rig.stop()
    }

    @Test
    fun `a failed install is retried by the next identical demand and keeps its anchor`() = runTest {
        val rig = OdometerTestRig(this)
        rig.gps.failNextTrack = true
        rig.install("A")
        assertNull("the failed install left GPS off", rig.repo.trackingRun)
        val anchor = rig.repo.sessionAnchorMeters("A")!!

        rig.install("A")
        assertNotNull("the same demand again is not discarded", rig.repo.trackingRun)
        assertEquals("the retry does not re-anchor", anchor, rig.repo.sessionAnchorMeters("A")!!, 0.0)
        assertEquals(listOf("track true", "track true"), rig.gps.calls)
        assertEquals(1, tree.records.count { it.message.startsWith("Odometer start total_m=") })

        advanceTimeBy(OdometerRecorder.HEARTBEAT_MS)
        runCurrent()
        assertTrue("…and the heartbeat runs", tree.records.any { it.message.startsWith("Odometer beat ") })
        rig.stop()
    }

    @Test
    fun `the last demand wins when several are queued before the worker runs`() = runTest {
        val rig = OdometerTestRig(this)
        rig.install("A")
        rig.recorder.onStateInstalled(OdometerDemand(listOf("A"), tracking = false), restored = false)
        rig.recorder.onStateInstalled(OdometerDemand(listOf("A"), tracking = true), restored = false)
        runCurrent()
        assertNotNull("moving, parked, moving ends tracking", rig.repo.trackingRun)
        assertEquals(listOf("track true", "track false", "track true"), rig.gps.calls)
        assertEquals(1, tree.records.count { it.message.startsWith("Odometer start total_m=") })
        assertEquals("one anchor", 0.0, rig.repo.sessionAnchorMeters("A")!!, 0.0)
        rig.stop()
    }

    @Test
    fun `restoresAllAnchorsBeforeTracking`() = runTest {
        val store = ReplayEdges.MemoryPreferences()
        val saved = OdometerLocalDataSource(store)
        saved.saveTotalMeters(5_000.0)
        saved.saveSessionAnchor("A", 1_000.0)
        saved.saveSessionAnchor("B", 3_000.0)
        val loading = CompletableDeferred<Unit>()
        val rig = OdometerTestRig(this, store, loadGate = loading)

        // The relaunch restores two concurrent shifts and a third with no saved anchor; a new shift starts meanwhile.
        rig.install("A", "B", "C", restored = true)
        rig.install("A", "B", "C", "D")
        assertTrue("nothing runs while the total loads", rig.gps.calls.isEmpty())
        assertNull("…and no anchor is made from an unloaded total", rig.repo.sessionAnchorMeters("D"))

        loading.complete(Unit)
        runCurrent()
        assertEquals("both saved anchors survive", 1_000.0, rig.repo.sessionAnchorMeters("A")!!, 0.0)
        assertEquals(3_000.0, rig.repo.sessionAnchorMeters("B")!!, 0.0)
        assertNull("a restored shift without a saved anchor gets none", rig.repo.sessionAnchorMeters("C"))
        assertEquals("a new shift anchors at the loaded total, not zero", 5_000.0, rig.repo.sessionAnchorMeters("D")!!, 0.0)
        assertEquals("GPS starts only after the anchors are in", listOf("track true", "track true"), rig.gps.calls)
        assertTrue(
            "the missing anchor is reported",
            tree.records.any { it.priority == Log.WARN && "anchor missing" in it.message && "C" in it.message },
        )
        assertTrue(
            "its readings say missing rather than inventing a number",
            tree.records.any { it.message == "Odometer resume total_m=5000 session=C anchor_m=missing tracking=1 expected=1" },
        )
        rig.stop()
    }
}
