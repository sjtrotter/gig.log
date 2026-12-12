package cloud.trotter.log.gig.state.odometer

import android.util.Log
import cloud.trotter.log.gig.core.pipeline.SensitiveTextMarkers
import cloud.trotter.log.gig.test.util.RecordingTree
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber

/**
 * #917: the odometer's INFO readings, written by the recorder itself (never by the effect engine), are enough for the
 * desk to rebuild each shift's miles from the shareable log alone: a shift's last `total_m` minus its `anchor_m`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OdometerHeartbeatTest {

    private val tree = RecordingTree()

    @Before
    fun plant() = Timber.plant(tree)

    @After
    fun uproot() = Timber.uproot(tree)

    private data class Reading(
        val mark: String,
        val totalM: Long,
        val session: String,
        val anchorM: Long?,
        val tracking: Int,
        val expected: Int,
    )

    private val shape = Regex("""Odometer (\w+) total_m=(\d+) session=(\S+) anchor_m=(\d+|missing) tracking=([01]) expected=([01])""")

    private fun readings(): List<Reading> = tree.records
        .filter { it.priority == Log.INFO && it.tag == "Odometer" }
        .mapNotNull { shape.matchEntire(it.message) }
        .map { m ->
            val g = m.groupValues
            Reading(g[1], g[2].toLong(), g[3], g[4].toLongOrNull(), g[5].toInt(), g[6].toInt())
        }

    /** A shift's miles in meters, from its readings only. */
    private fun rebuilt(session: String): Long {
        val own = readings().filter { it.session == session }
        return own.last().totalM - own.first { it.anchorM != null }.anchorM!!
    }

    @Test
    fun `reconstructsSessionWithoutEffectDrain`() = runTest {
        val rig = OdometerTestRig(this)
        rig.install("A")
        // 100 m every 10 s for three minutes. B lives for one 10 s step between two heartbeats.
        for (i in 0..18) {
            rig.fix(i * 100.0, i * 10_000L)
            when (i) {
                7 -> rig.install("A", "B")
                8 -> rig.install("A")
            }
            advanceTimeBy(10_000L)
        }
        runCurrent()
        rig.install()

        assertEquals("A drove the whole run", 1_800L, rebuilt("A"))
        assertEquals("B, shorter than a heartbeat, has its own start and end", 100L, rebuilt("B"))
        assertEquals(listOf("start", "end"), readings().filter { it.session == "B" }.map { it.mark })
        val beats = readings().filter { it.mark == "beat" }
        assertEquals("one heartbeat a minute while A was live", 3, beats.size)
        assertTrue(beats.all { it.session == "A" && it.tracking == 1 && it.expected == 1 })
    }

    @Test
    fun `parkedAndUnexpectedlyStoppedDiffer`() = runTest {
        val rig = OdometerTestRig(this)
        rig.install("A", tracking = false)
        rig.gps.refuseStart = true
        rig.install("A", tracking = true)
        advanceTimeBy(OdometerRecorder.HEARTBEAT_MS)
        runCurrent()

        val parked = readings().first { it.mark == "start" }
        val failed = readings().first { it.mark == "beat" }
        assertEquals("parked: off, and meant to be", 0 to 0, parked.tracking to parked.expected)
        assertEquals("failed: off, but meant to be on", 0 to 1, failed.tracking to failed.expected)
        assertNotEquals(parked.tracking to parked.expected, failed.tracking to failed.expected)

        rig.gps.refuseStart = false
        rig.install("A", tracking = false)
        rig.install("A", tracking = true)
        rig.fix(0.0, 0L)
        rig.fix(100.0, 10_000L)
        rig.install()

        val latitude = OdometerTestRig.LATITUDE.toString().take(6)
        val longitude = OdometerTestRig.LONGITUDE.toString().take(7)
        tree.records.forEach { record ->
            assertTrue("no coordinate in [${record.tag}] ${record.message}", latitude !in record.message && longitude !in record.message)
        }
        tree.records.filter { it.priority >= Log.INFO }.forEach { record ->
            assertNull("the shareable scrubber passes [${record.tag}] ${record.message}", SensitiveTextMarkers.findMarker(record.message))
        }
    }
}
