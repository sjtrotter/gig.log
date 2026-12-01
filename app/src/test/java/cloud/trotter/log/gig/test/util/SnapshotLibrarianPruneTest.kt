package cloud.trotter.log.gig.test.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Guards [SnapshotLibrarian.pruneFolder] — the one piece of test infrastructure that
 * **deletes committed corpus** (#929).
 *
 * It had no test of its own, and the two footguns it shipped with were only caught by a
 * human noticing a suspicious `git status`: PR #926's pass deleted 8 `dropoff_pre_arrival`
 * + 1 `ratings` fixture because the corpus carries two capture naming conventions whose
 * lexical order is inverted against their chronology.
 */
class SnapshotLibrarianPruneTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** The corpus folder under test, and where the at-cap safe holds a newcomer (#1308). */
    private val corpus: File by lazy { temp.newFolder("offer_popup") }
    private val holding: File by lazy { temp.newFolder("AT_CAP") }

    // A snapshot file distinct only in its text content — that is what the
    // fingerprint keys on (dynamic price/time tokens are stripped).
    private fun write(name: String, content: String): File =
        corpus.resolve(name).apply {
            writeText(
                """{"text":"$content","bounds":{"left":0,"top":0,"right":1,"bottom":1}}""",
            )
        }

    /** A well-formed current-convention name whose capture day is [day]. */
    private fun dayName(day: Int): String =
        "2026-07-%02d_10-00-00-000__doordash__accessibility.window__idle_map__%06x.json"
            .format(day, day)

    private fun surviving(): Set<String> =
        corpus.listFiles()!!.map { it.name }.toSet()

    private fun prune(addedFilename: String? = null): SnapshotLibrarian.HeldAtCap? =
        SnapshotLibrarian.pruneFolder(corpus, addedFilename = addedFilename, holdingRoot = holding)

    // =========================================================================
    // Timestamp ordering (the #929 sighting)
    // =========================================================================

    @Test
    fun `the newer capture survives a duplicate pair spanning both naming conventions`() {
        // Legacy `yyyyMMdd_HHmmss_SSS` sorts ABOVE current `yyyy-MM-dd_HH-mm-ss-SSS`
        // lexically ('0' > '-'), so a filename sort kept the January file and deleted the
        // July one. Same content ⇒ exactly one survives; it must be the newer capture.
        val legacyJan = write("20260128_155954_491_MAIN_MAP_IDLE.json", "Chipotle")
        val currentJul = write(
            "2026-07-17_18-08-53-720__doordash__accessibility.window__idle_map__81c084.json",
            "Chipotle",
        )

        prune()

        assertEquals(setOf(currentJul.name), surviving())
        assertTrue("the older legacy-named capture should have been pruned", !legacyJan.exists())
    }

    @Test
    fun `capture timestamps parse from both conventions and are ordered chronologically`() {
        val legacy = SnapshotLibrarian.captureTimestampOf("20260128_155954_491_MAIN_MAP_IDLE.json")
        val current = SnapshotLibrarian.captureTimestampOf(
            "2026-07-17_18-08-53-720__doordash__accessibility.window__idle_map__81c084.json",
        )
        val undated = SnapshotLibrarian.captureTimestampOf("c46728d0.json")

        assertTrue("July 2026 must sort after January 2026", current > legacy)
        assertEquals("an un-timestamped name sorts as oldest", Long.MIN_VALUE, undated)
    }

    // =========================================================================
    // The at-cap safe
    // =========================================================================

    @Test
    fun `a full folder keeps every incumbent and holds the newcomer instead of deleting it`() {
        val incumbents = (1..15).map { write(dayName(it), "store$it") }
        val newcomer = write(dayName(30), "brand-new-store")
        val newcomerBytes = newcomer.readText()

        val held = prune(newcomer.name)

        assertEquals(
            "every incumbent must survive — the newcomer is the one that has not earned a slot",
            incumbents.map { it.name }.toSet(),
            surviving(),
        )
        assertNotNull("an at-cap newcomer must be reported, never dropped silently (#1308)", held)
        assertEquals("offer_popup", held!!.folder)
        assertEquals(newcomer.name, held.filename)
        val expectedHome = holding.resolve("offer_popup").resolve(newcomer.name)
        assertEquals(expectedHome, held.heldAt)
        assertTrue("the newcomer must be moved to the holding folder, not deleted", expectedHome.exists())
        assertEquals(newcomerBytes, expectedHome.readText())
    }

    @Test
    fun `a full folder holds the newcomer even when it duplicates an incumbent`() {
        val incumbents = (1..15).map { write(dayName(it), "store$it") }
        val newcomer = write(dayName(30), "store1")

        val held = prune(newcomer.name)

        assertEquals(incumbents.map { it.name }.toSet(), surviving())
        assertEquals(newcomer.name, held?.filename)
        assertTrue(holding.resolve("offer_popup").resolve(newcomer.name).exists())
    }

    @Test
    fun `a folder hand-placed past the cap keeps every incumbent and holds the newcomer`() {
        // offer_popup and pickup_wait_survey sit past 15 by hand; intake must not trim them.
        val incumbents = (1..20).map { write(dayName(it), "store$it") }
        val newcomer = write(dayName(30), "brand-new-store")

        val held = prune(newcomer.name)

        assertEquals(incumbents.map { it.name }.toSet(), surviving())
        assertEquals(newcomer.name, held?.filename)
    }

    @Test
    fun `a second hold of the same filename lands beside the first and never overwrites it`() {
        (1..15).forEach { write(dayName(it), "store$it") }
        val earlierHold = holding.resolve("offer_popup").apply { mkdirs() }.resolve(dayName(30))
        earlierHold.writeText("an earlier held capture")
        val newcomer = write(dayName(30), "brand-new-store")
        val newcomerBytes = newcomer.readText()

        val held = prune(newcomer.name)

        assertEquals("an earlier held file must survive untouched", "an earlier held capture", earlierHold.readText())
        assertNotNull(held)
        assertTrue("the newcomer must not reuse the taken name", held!!.heldAt != earlierHold)
        assertEquals(earlierHold.parentFile, held.heldAt.parentFile)
        assertEquals(newcomerBytes, held.heldAt.readText())
        assertTrue("the newcomer left the capped folder", !newcomer.exists())
    }

    @Test
    fun `a hold that cannot move throws and leaves the newcomer in place`() {
        val incumbents = (1..15).map { write(dayName(it), "store$it") }
        val newcomer = write(dayName(30), "brand-new-store")
        val blockedRoot = temp.newFile("not-a-directory")

        assertThrows(IllegalStateException::class.java) {
            SnapshotLibrarian.pruneFolder(corpus, addedFilename = newcomer.name, holdingRoot = blockedRoot)
        }

        assertEquals(
            "a failed hold deletes nothing",
            (incumbents + newcomer).map { it.name }.toSet(),
            surviving(),
        )
    }

    @Test
    fun `the end-of-run check names every held file and its folder`() {
        val held = listOf(
            SnapshotLibrarian.HeldAtCap("offer_popup", "a.json", holding.resolve("offer_popup/a.json")),
            SnapshotLibrarian.HeldAtCap("pickup_wait_survey", "b.json", holding.resolve("pickup_wait_survey/b.json")),
        )

        val error = assertThrows(AssertionError::class.java) {
            SnapshotLibrarian.failIfIntakeIncomplete(held, emptyList())
        }

        val message = error.message.orEmpty()
        assertTrue(message, "offer_popup/a.json" in message)
        assertTrue(message, "pickup_wait_survey/b.json" in message)
        assertTrue(message, "past its cap" in message)
    }

    @Test
    fun `the end-of-run check names every file whose archive or prune threw`() {
        val errors = listOf(SnapshotLibrarian.intakeError("c.json", IllegalStateException("disk full")))

        val error = assertThrows(AssertionError::class.java) {
            SnapshotLibrarian.failIfIntakeIncomplete(emptyList(), errors)
        }

        val message = error.message.orEmpty()
        assertTrue(message, "c.json" in message)
        assertTrue(message, "IllegalStateException" in message)
        assertTrue(message, "disk full" in message)
    }

    @Test
    fun `the end-of-run check passes when nothing was held or failed`() {
        SnapshotLibrarian.failIfIntakeIncomplete(emptyList(), emptyList())
    }

    @Test
    fun `below cap the newcomer is admitted and nothing is deleted`() {
        val incumbents = (1..3).map { write(dayName(it), "store$it") }
        val newcomer = write(dayName(30), "brand-new-store")

        val held = prune(newcomer.name)

        assertEquals((incumbents + newcomer).map { it.name }.toSet(), surviving())
        assertNull(held)
        assertTrue("below cap nothing is held", holding.listFiles()!!.isEmpty())
    }

    @Test
    fun `below cap a fresher capture of identical content still replaces the incumbent`() {
        // The safe is scoped to the at-cap case on purpose: the newest-per-fingerprint
        // refresh is the retention policy's whole point and must survive #929's fix.
        val stale = write(dayName(1), "store1")
        val other = write(dayName(2), "store2")
        val fresh = write(dayName(30), "store1")

        val held = prune(fresh.name)

        assertEquals(setOf(other.name, fresh.name), surviving())
        assertTrue("the stale duplicate should have been pruned", !stale.exists())
        assertNull("a below-cap refresh holds nothing", held)
    }
}
