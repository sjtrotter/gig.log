package cloud.trotter.log.gig.core.data.capture

import android.content.Context
import cloud.trotter.log.gig.domain.capture.CaptureFileNames
import cloud.trotter.log.gig.domain.capture.CensusEnvelopeSink
import cloud.trotter.log.gig.domain.census.CensusUploadStats
import cloud.trotter.log.gig.domain.pipeline.PipelineRegistry
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * #1722: an UNKNOWN screen `FrameGate` refused is written to disk only. It is never held for census pairing, its
 * dedup does not hide a later admitted sighting of the same layout from the census path, and the file name carries
 * the captureId so two saves in one millisecond never overwrite each other.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DiskCaptureBusDiskOnlyTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Sink : CensusEnvelopeSink {
        override val isEnabled = true
        val held = mutableListOf<String>()
        override fun hold(captureId: String, platform: Platform, envelopeJson: String) { held += captureId }
        override suspend fun invalidate() = Unit
        override fun pair(captureId: String, fingerprint: String) = false
    }

    private val screen = PipelineRegistry.SCREEN_PIPELINE_ID
    private val sink = Sink()

    private fun bus(): DiskCaptureBus {
        val context = mock<Context> { on { getExternalFilesDir(null) } doReturn tmp.root }
        // One fixed instant: every capture shares the same millisecond.
        val clock = Clock.fixed(Instant.parse("2026-12-01T12:00:00.123Z"), ZoneOffset.UTC)
        return DiskCaptureBus(context, UnconfinedTestDispatcher(), sink, CensusUploadStats(), clock)
    }

    private fun files(): List<File> = tmp.root.walkTopDown().filter { it.isFile }.toList()

    @Test fun `a disk-only offer writes the file and never holds a census envelope`() {
        val bus = bus()
        assertEquals("cap-1", bus.offerDiskOnly("cap-1", screen, UNKNOWN_TARGET, "doordash", "{}", 7))
        assertTrue(sink.held.isEmpty())
        assertEquals(1, files().size)
    }

    @Test fun `a disk-only save does not hide a later admitted sighting from the census`() {
        val bus = bus()
        bus.offerDiskOnly("refused", screen, UNKNOWN_TARGET, "doordash", "{}", 7)
        assertNull("the same layout again on the disk-only path is deduped", bus.offerDiskOnly("again", screen, UNKNOWN_TARGET, "doordash", "{}", 7))
        assertEquals("admitted", bus.offer("admitted", screen, UNKNOWN_TARGET, "doordash", "{}", 7))
        assertEquals(listOf("admitted"), sink.held)
        assertNull("once admitted, the disk-only path defers to the census seen-set", bus.offerDiskOnly("later", screen, UNKNOWN_TARGET, "doordash", "{}", 7))
        assertNull(bus.offer("admitted-again", screen, UNKNOWN_TARGET, "doordash", "{}", 7))
        assertEquals(2, files().size)
    }

    @Test fun `two saves in one millisecond with the same hash never overwrite`() {
        val bus = bus()
        // No dedup hash: both fall back to the envelope's own hash, identical here.
        bus.offer("aaaaaaaa-1111", screen, UNKNOWN_TARGET, "doordash", "{}", null)
        bus.offer("bbbbbbbb-2222", screen, UNKNOWN_TARGET, "doordash", "{}", null)
        // Same hash and millisecond in different buckets.
        bus.offerDiskOnly("cccccccc-3333", screen, UNKNOWN_TARGET, "uber", "{}", 9)
        bus.offer("dddddddd-4444", screen, UNKNOWN_TARGET, "doordash", "{}", 9)
        val names = files().map { it.name }.sorted()
        assertEquals(4, names.size)
        val hex = CaptureFileNames.hashHex("{}".hashCode())
        assertTrue(names.any { it.endsWith("__${hex}__aaaaaaaa.json") })
        assertTrue(names.any { it.endsWith("__${hex}__bbbbbbbb.json") })
        // The leading timestamp and the platform segment that tooling reads are unchanged.
        assertTrue(names.all { it.startsWith(names.first().substringBefore("__")) })
        assertEquals(setOf("doordash", "uber"), names.map { it.split("__")[1] }.toSet())
    }
}
