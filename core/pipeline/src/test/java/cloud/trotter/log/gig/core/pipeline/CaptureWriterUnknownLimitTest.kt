package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.core.pipeline.rules.NoRedaction
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions

/**
 * #1722: [CaptureWriter]'s side of the per-platform UNKNOWN capture limit. A sensitive-backstop drop spends no slot,
 * a disabled bus (release) touches no limiter state, and a frame `FrameGate` admitted is never refused by the limit.
 */
class CaptureWriterUnknownLimitTest {

    /** Records every offer by path; `dedupAll` makes the bus refuse every disk-only write (its seen-set). */
    private class RecordingBus(var dedupAll: Boolean = false) : CaptureBus {
        val admitted = mutableListOf<Int?>()
        val diskOnly = mutableListOf<Int?>()
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String { admitted += contentHash; return captureId }

        override fun offerDiskOnly(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String? { diskOnly += contentHash; return captureId.takeUnless { dedupAll } }
    }

    private val doordash = requireNotNull(Platform.DoorDash.packageName)
    private val cap = 4
    private val bus = RecordingBus()
    private val stats = PipelineStats()
    private val writer = CaptureWriter(bus, stats, UnknownCaptureLimiter(burstCap = cap))

    /** A distinct, text-free layout per [n] (the view id changes the `stableHash`). */
    private fun layout(n: Int, text: String = "Some new promo screen") =
        UiNode(viewIdResourceName = "layout_$n", children = listOf(UiNode(text = text)))

    private fun event(tree: UiNode, title: String? = null) = PipelineEvent.Screen(
        timestamp = 1_000L,
        tree = tree,
        snapshot = TreeSnapshot(
            tree = tree,
            packageName = doordash,
            windowContext = TreeSnapshot.WindowContext(
                windowId = 7, windowType = 1, windowTitle = title, windowLayer = 2,
                isActive = true, isFocused = true, totalWindowCount = 1,
            ),
        ),
        packageName = doordash,
    )

    private fun unknown() = Observation.Screen(
        timestamp = 1_000L, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
        flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
    )

    private fun saveUnadmitted(tree: UiNode, title: String? = null) =
        writer.captureUnadmittedScreen(unknown(), event(tree, title), NoRedaction)

    @Test fun `a tree-sensitive and a title-sensitive frame spend no slot`() {
        (1 until cap).forEach { assertNotNull(saveUnadmitted(layout(it)).captureId) }
        assertNull(saveUnadmitted(layout(100, text = "Available balance: \$152.10")).captureId)
        assertNull(saveUnadmitted(layout(101), title = "Available balance: \$152.10").captureId)
        assertEquals(2L, stats.scrubbedUnknownCaptureCount)

        assertNotNull("the last slot is still free", saveUnadmitted(layout(cap)).captureId)
        assertNull("now the cap is reached", saveUnadmitted(layout(cap + 1)).captureId)
        assertEquals(cap, bus.diskOnly.size)
        assertEquals(1L, stats.unknownCaptureSkippedCapCount)
    }

    @Test fun `a repeated layout is skipped and counted as a duplicate`() {
        assertNotNull(saveUnadmitted(layout(1)).captureId)
        assertNull(saveUnadmitted(layout(1, text = "other text, same layout")).captureId)
        assertEquals(1, bus.diskOnly.size)
        assertEquals(1L, stats.unknownCaptureSkippedDuplicateCount)
    }

    @Test fun `a write the bus refused spends no slot`() {
        bus.dedupAll = true
        (1..cap + 2).forEach { assertNull(saveUnadmitted(layout(it)).captureId) }
        bus.dedupAll = false
        assertNotNull(saveUnadmitted(layout(50)).captureId)
        assertEquals(0L, stats.unknownCaptureSkippedCapCount)
    }

    @Test fun `an admitted frame always reaches the census-eligible offer, even past the cap`() {
        (1..cap + 2).forEach { writer.captureScreen(unknown(), event(layout(it)), NoRedaction) }
        writer.captureScreen(unknown(), event(layout(1)), NoRedaction) // a repeat: still offered, the bus dedups
        assertEquals(cap + 3, bus.admitted.size)
        assertEquals(0, bus.diskOnly.size)
        assertNull("the admitted saves filled the cap for disk-only frames", saveUnadmitted(layout(99)).captureId)
    }

    /** Dedups like `DiskCaptureBus`: `offer` by its own seen-set; `offerDiskOnly` by both sets. Counts files. */
    private class DiskLikeBus : CaptureBus {
        private val admittedSeen = mutableSetOf<Int?>()
        private val diskOnlySeen = mutableSetOf<Int?>()
        var files = 0
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String? = if (admittedSeen.add(contentHash)) captureId.also { files++ } else null

        override fun offerDiskOnly(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String? = if (contentHash !in admittedSeen && diskOnlySeen.add(contentHash)) captureId.also { files++ } else null
    }

    @Test fun `a layout saved disk-only and later written again on admission spends two slots, so files never pass the cap`() {
        val bus = DiskLikeBus()
        val stats = PipelineStats()
        val writer = CaptureWriter(bus, stats, UnknownCaptureLimiter(burstCap = cap))
        val h = layout(1)
        // The gate refused H (its cap or dedup): saved disk-only.
        assertNotNull(writer.captureUnadmittedScreen(unknown(), event(h), NoRedaction).captureId)
        // H left the gate's LRU and was admitted: the census path writes it again (and holds it).
        assertNotNull(writer.captureScreen(unknown(), event(h), NoRedaction).captureId)
        assertEquals(2, bus.files)
        // Refused new layouts may now fill only what is left of the cap.
        (2..cap + 5).forEach { writer.captureUnadmittedScreen(unknown(), event(layout(it)), NoRedaction) }
        assertEquals(cap, bus.files)
        assertEquals(6L, stats.unknownCaptureSkippedCapCount)
    }

    @Test fun `a recognized frame never goes through the disk-only path`() {
        val recognized = unknown().copy(ruleId = "doordash.screen.offer", target = "offer")
        val event = event(layout(1))
        assertSame(recognized, writer.captureUnadmittedScreen(recognized, event, NoRedaction))
        assertEquals(0, bus.diskOnly.size)
    }

    @Test fun `a disabled bus touches no limiter state`() {
        val limiter = mock<UnknownCaptureLimiter>()
        val disabled: CaptureBus = mock { on { isEnabled } doReturn false }
        val writer = CaptureWriter(disabled, PipelineStats(), limiter)
        val obs = unknown()
        assertSame(obs, writer.captureScreen(obs, event(layout(1)), NoRedaction))
        assertSame(obs, writer.captureUnadmittedScreen(obs, event(layout(2)), NoRedaction))
        verifyNoInteractions(limiter)
        assertEquals(false, writer.isEnabled)
    }
}
