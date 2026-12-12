package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.core.pipeline.rules.NoRedaction
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.ParsedFields
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber

/**
 * #1778: a sensitive screen left open drops every frame but WARNs once per run, and the run's end writes one INFO
 * with the frame count. No line names the marker itself.
 */
class CaptureWriterSensitiveRunTest {

    private class Recorder : Timber.Tree() {
        val lines = mutableListOf<Pair<Int, String>>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines += priority to message
        }
    }

    private object SinkBus : CaptureBus {
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String = captureId
    }

    private val recorder = Recorder()
    private val stats = PipelineStats()
    private val writer = CaptureWriter(SinkBus, stats)

    private val transfer = requireNotNull(SensitiveTextMarkers.findMarker("Transfer out"))
    private val cashOut = requireNotNull(SensitiveTextMarkers.findMarker("Cash out"))

    @Before fun plant() = Timber.plant(recorder)

    @After fun uproot() = Timber.uproot(recorder)

    private fun frame(text: String, atMs: Long) {
        val tree = UiNode(viewIdResourceName = "root", children = listOf(UiNode(text = text)))
        writer.captureScreen(
            Observation.Screen(
                timestamp = atMs, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
            ),
            PipelineEvent.Screen(
                timestamp = atMs,
                tree = tree,
                snapshot = TreeSnapshot(tree = tree, packageName = "com.doordash.driverapp"),
                packageName = "com.doordash.driverapp",
            ),
            NoRedaction,
        )
    }

    private fun warns() = recorder.lines.filter { it.first == WARN }.map { it.second }
    private fun infos() = recorder.lines.filter { it.first == INFO }.map { it.second }

    @Test fun `five drops with one marker WARN once and count five, and a clean frame closes the run`() {
        (0 until 5).forEach { frame("Transfer out", atMs = 1_000L + it * 1_000L) }

        assertEquals(1, warns().size)
        assertTrue(warns().single().endsWith(" — entering a drop run"))
        assertEquals(5L, stats.scrubbedUnknownCaptureCount)
        assertTrue(infos().none { it.startsWith("Capture drop run ended:") })

        frame("Some new promo screen", atMs = 9_000L)

        val closing = infos().filter { it.startsWith("Capture drop run ended:") }
        assertEquals(1, closing.size)
        assertTrue(closing.single(), closing.single().contains("5 frames"))
        assertTrue(closing.single(), closing.single().contains("'${MarkerLogId.of(transfer)}'"))
        assertEquals(1, warns().size)
    }

    @Test fun `a different marker mid-run closes the first run and opens a second`() {
        assertNotEquals(MarkerLogId.of(transfer), MarkerLogId.of(cashOut))
        frame("Transfer out", atMs = 1_000L)
        frame("Transfer out", atMs = 2_000L)
        frame("Cash out", atMs = 3_000L)

        val closing = infos().filter { it.startsWith("Capture drop run ended:") }
        assertEquals(1, closing.size)
        assertTrue(closing.single(), closing.single().contains("'${MarkerLogId.of(transfer)}', 2 frames"))
        assertEquals(2, warns().size)
        assertTrue(warns()[1], warns()[1].contains("'${MarkerLogId.of(cashOut)}'"))
        assertEquals(3L, stats.scrubbedUnknownCaptureCount)
    }

    @Test fun `no line names the marker itself`() {
        (0 until 3).forEach { frame("Transfer out", atMs = 1_000L + it) }
        frame("Cash out", atMs = 5_000L)
        frame("Some new promo screen", atMs = 6_000L)

        assertTrue(recorder.lines.isNotEmpty())
        for ((_, line) in recorder.lines) {
            assertTrue(line, !line.contains(transfer, ignoreCase = true))
            assertTrue(line, !line.contains(cashOut, ignoreCase = true))
        }
    }

    private companion object {
        // android.util.Log priorities, inlined so the test needs no Android stub.
        const val INFO = 4
        const val WARN = 5
    }
}
