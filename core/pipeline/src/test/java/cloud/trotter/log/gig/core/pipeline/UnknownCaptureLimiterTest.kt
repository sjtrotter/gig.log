package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.UnknownCaptureLimiter.Decision.SAVE
import cloud.trotter.log.gig.core.pipeline.UnknownCaptureLimiter.Decision.SKIP_CAP
import cloud.trotter.log.gig.core.pipeline.UnknownCaptureLimiter.Decision.SKIP_DUPLICATE
import cloud.trotter.log.gig.domain.capture.CaptureFileNames
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber
import android.util.Log

/**
 * #1722: the per-platform limit on UNKNOWN screens saved to disk. One platform's flood never closes another's
 * cap, the dedup is exact-layout and per platform, and the quiet re-arm is per platform.
 */
class UnknownCaptureLimiterTest {

    private data class Line(val priority: Int, val tag: String?, val message: String)

    private class Recorder : Timber.Tree() {
        val lines = mutableListOf<Line>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines += Line(priority, tag, message)
        }
    }

    private val recorder = Recorder()

    @Before fun plant() = Timber.plant(recorder)

    @After fun uproot() = Timber.uproot(recorder)

    private val a = Platform.DoorDash
    private val b = Platform.Uber
    private val quiet = UnknownCaptureLimiter.QUIET_GAP_MS

    /** A limiter at a small cap so a test can fill it; the shipped defaults are pinned separately. */
    private fun limiter(cap: Int = 3, memory: Int = 32, maxLogged: Int = 512) =
        UnknownCaptureLimiter(layoutMemory = memory, burstCap = cap, quietGapMs = quiet, maxLoggedSkips = maxLogged)

    private fun UnknownCaptureLimiter.fill(platform: Platform, hashes: IntRange, at: Long = 1_000L) =
        hashes.map { decide(platform, it, at) }

    @Test fun `the shipped defaults are 32 remembered layouts, 300 per burst, 30 min quiet`() {
        assertEquals(32, UnknownCaptureLimiter.LAYOUT_MEMORY)
        assertEquals(300, UnknownCaptureLimiter.BURST_CAP)
        assertEquals(30 * 60 * 1000L, UnknownCaptureLimiter.QUIET_GAP_MS)
        assertEquals(512, UnknownCaptureLimiter.MAX_LOGGED_SKIPS)
    }

    @Test fun `one platform at its cap does not stop another platform's new layout`() {
        val limiter = limiter()
        assertEquals(listOf(SAVE, SAVE, SAVE), limiter.fill(a, 1..3))
        assertEquals(SKIP_CAP, limiter.decide(a, 4, 2_000L))
        assertEquals(SAVE, limiter.decide(b, 4, 2_000L))
    }

    @Test fun `the same layout twice on one platform saves once`() {
        val limiter = limiter()
        assertEquals(SAVE, limiter.decide(a, 7, 1_000L))
        assertEquals(SKIP_DUPLICATE, limiter.decide(a, 7, 2_000L))
    }

    @Test fun `the same layout on two platforms saves on both`() {
        val limiter = limiter()
        assertEquals(SAVE, limiter.decide(a, 7, 1_000L))
        assertEquals(SAVE, limiter.decide(b, 7, 1_000L))
    }

    @Test fun `a remembered layout is a duplicate even at the cap, and a refreshed one stays remembered`() {
        val limiter = limiter(cap = 3, memory = 2)
        limiter.fill(a, 1..2)
        assertEquals(SKIP_DUPLICATE, limiter.decide(a, 1, 1_100L)) // refreshes 1; 2 is now the eldest
        assertEquals(SAVE, limiter.decide(a, 3, 1_200L)) // evicts 2
        assertEquals(SKIP_DUPLICATE, limiter.decide(a, 1, 1_300L))
        assertEquals(SKIP_CAP, limiter.decide(a, 2, 1_400L))
    }

    @Test fun `a full cap skips new layouts until that platform is quiet for 30 min`() {
        val limiter = limiter()
        limiter.fill(a, 1..3)
        assertEquals(SKIP_CAP, limiter.decide(a, 4, 1_000L + quiet))
        assertEquals(SAVE, limiter.decide(a, 5, 1_000L + quiet + quiet + 1))
    }

    @Test fun `another platform's activity does not keep a quiet platform closed, nor re-arm a busy one`() {
        val limiter = limiter()
        limiter.fill(a, 1..3)
        limiter.fill(b, 1..3)
        // b keeps flooding; a goes quiet.
        var t = 1_000L
        repeat(40) { t += 60_000L; assertEquals(SKIP_CAP, limiter.decide(b, 100 + it, t)) }
        assertEquals("a re-arms on its own quiet", SAVE, limiter.decide(a, 4, t))
        assertEquals("b stays closed", SKIP_CAP, limiter.decide(b, 200, t + 1))
    }

    @Test fun `skipped attempts extend the quiet window`() {
        val limiter = limiter()
        limiter.fill(a, 1..3)
        val late = 1_000L + quiet - 1
        assertEquals(SKIP_CAP, limiter.decide(a, 4, late))
        assertEquals("30 min after the FIRST save but not after the skip", SKIP_CAP, limiter.decide(a, 5, 1_000L + quiet + 10))
        assertEquals(SAVE, limiter.decide(a, 6, 1_000L + quiet + 10 + quiet + 1))
    }

    @Test fun `an out-of-order timestamp never moves the quiet anchor backwards`() {
        val limiter = limiter()
        limiter.fill(a, 1..3, at = 10 * quiet)
        assertEquals(SKIP_CAP, limiter.decide(a, 4, 1_000L)) // stale timestamp: no fake quiet gap
        assertEquals(SKIP_CAP, limiter.decide(a, 5, 10 * quiet + quiet))
    }

    @Test fun `every admitted write spends a slot, a remembered layout included, and an unwritten one does not`() {
        val limiter = limiter(cap = 3)
        limiter.recordAdmitted(a, 1, 1_000L, written = true)
        limiter.recordAdmitted(a, 1, 1_000L, written = true) // a second file of a remembered layout: charged
        limiter.recordAdmitted(a, 2, 1_000L, written = false) // the bus wrote nothing: remembered, not charged
        assertEquals(SKIP_DUPLICATE, limiter.decide(a, 2, 1_000L))
        assertEquals(SAVE, limiter.decide(a, 3, 1_000L))
        assertEquals(SKIP_CAP, limiter.decide(a, 4, 1_000L))
    }

    @Test fun `an admitted write is never refused, even past the cap`() {
        val limiter = limiter(cap = 3)
        limiter.fill(a, 1..3)
        limiter.recordAdmitted(a, 4, 1_000L, written = true)
        assertEquals(SKIP_DUPLICATE, limiter.decide(a, 4, 1_000L))
        limiter.refund(a)
        assertEquals("4 files against a cap of 3: one refund still leaves it closed", SKIP_CAP, limiter.decide(a, 5, 1_000L))
    }

    @Test fun `a refunded slot can be spent on a new layout`() {
        val limiter = limiter()
        limiter.fill(a, 1..3)
        limiter.refund(a)
        assertEquals(SAVE, limiter.decide(a, 4, 1_000L))
        assertEquals(SKIP_CAP, limiter.decide(a, 5, 1_000L))
    }

    @Test fun `one WARN per platform per burst at the cap, naming the platform`() {
        val limiter = limiter()
        limiter.fill(a, 1..3)
        limiter.fill(a, 4..6)
        limiter.fill(b, 1..3)
        limiter.fill(b, 4..5)
        val warns = recorder.lines.filter { it.priority == Log.WARN }
        assertEquals(2, warns.size)
        assertTrue(warns.all { it.tag == "Pipeline" })
        assertTrue(warns[0].message.startsWith("UNKNOWN capture cap (3) reached for ${a.wire} "))
        assertTrue(warns[1].message.startsWith("UNKNOWN capture cap (3) reached for ${b.wire} "))
        // A new burst after a quiet gap warns again.
        limiter.fill(a, 10..13, at = 1_000L + quiet + 1)
        assertEquals(3, recorder.lines.count { it.priority == Log.WARN })
    }

    @Test fun `one DEBUG line per distinct skipped layout, bounded per burst`() {
        val limiter = limiter(maxLogged = 2)
        limiter.fill(a, 1..3)
        limiter.decide(a, 0x1abcdef, 1_000L)
        limiter.decide(a, 0x1abcdef, 1_000L) // not remembered (skipped), but logged once only
        limiter.decide(a, 9, 1_000L)
        limiter.decide(a, 10, 1_000L) // past the bound: counted, not logged
        val skips = recorder.lines.filter { it.priority == Log.DEBUG && it.message.startsWith("UNKNOWN capture skipped (cap)") }
        assertEquals(
            listOf(
                "UNKNOWN capture skipped (cap): platform=${a.wire} layout=${CaptureFileNames.hashHex(0x1abcdef)}",
                "UNKNOWN capture skipped (cap): platform=${a.wire} layout=${CaptureFileNames.hashHex(9)}",
            ),
            skips.map { it.message },
        )
        assertTrue(skips.all { it.tag == "Pipeline" })
    }

    @Test fun `the re-arm logs one DEBUG line with the platform, quiet minutes, saved and skipped counts`() {
        val limiter = limiter()
        limiter.fill(a, 1..3)
        limiter.fill(a, 4..5)
        limiter.decide(a, 6, 1_000L + 31 * 60_000L)
        val rearms = recorder.lines.filter { it.message.startsWith("UNKNOWN capture cap re-armed") }
        assertEquals(
            listOf("UNKNOWN capture cap re-armed: platform=${a.wire} after 31 min quiet (saved=3 skippedNewLayouts=2)"),
            rearms.map { it.message },
        )
        assertEquals(Log.DEBUG, rearms.single().priority)
        assertEquals("Pipeline", rearms.single().tag)
    }
}
