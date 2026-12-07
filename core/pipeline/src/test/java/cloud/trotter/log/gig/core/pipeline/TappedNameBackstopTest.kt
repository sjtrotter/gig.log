package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.core.pipeline.rules.NoRedaction
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.ParsedFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1671, #1703 — what an UNKNOWN envelope keeps of a customer's name and address when no rule claimed the frame, through
 * the real [CaptureWriter]. Every value is invented.
 */
class TappedNameBackstopTest {

    private class RecordingBus : CaptureBus {
        val envelopes = mutableListOf<String>()
        override fun offer(
            captureId: String,
            source: String,
            classification: String?,
            platform: String,
            envelopeJson: String,
            contentHash: Int?,
        ): String? {
            envelopes += envelopeJson
            return captureId
        }
    }

    private val bus = RecordingBus()
    private val stats = PipelineStats()
    private val writer = CaptureWriter(bus, stats)

    private fun click(node: UiNode, screenRuleId: String? = null): String {
        writer.captureClick(
            Observation.Click(
                timestamp = 1_000L, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
            ),
            PipelineEvent.Click(timestamp = 1_000L, node = node, packageName = PKG),
            screenTarget = screenRuleId?.let { "trip" },
            screenRuleId = screenRuleId,
            screenRedaction = NoRedaction,
        )
        return bus.envelopes.last()
    }

    private fun screen(tree: UiNode): String {
        writer.captureScreen(
            Observation.Screen(
                timestamp = 1_000L, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
            ),
            PipelineEvent.Screen(timestamp = 1_000L, tree = tree, snapshot = TreeSnapshot(tree, packageName = PKG), packageName = PKG),
            NoRedaction,
        )
        return bus.envelopes.last()
    }

    /** The tapped order card: a non-leaf Button whose own text and description carry the name and the order number. */
    private fun orderCard(text: String?, desc: String?) = UiNode(
        className = "android.widget.Button",
        text = text,
        contentDescription = desc,
        isClickable = true,
        children = listOf(UiNode(className = "android.widget.TextView", text = "Picked up")),
    )

    @Test
    fun `a name in a tapped button's own text or description masks on an UNKNOWN click (#1703)`() {
        for ((what, node) in mapOf(
            "text" to orderCard("Riley S. (1A2B3C)", null),
            "description" to orderCard(null, "Riley S. order 1A2B3C"),
            "all caps" to orderCard("RILEY S • #4F7A2", "Order details"),
        )) {
            for (screenRuleId in listOf(null, "test.screen.trip")) {
                val json = click(node, screenRuleId)
                assertFalse("$what ($screenRuleId): the name persisted", json.contains("Riley", ignoreCase = true))
                assertTrue("$what ($screenRuleId): the child label is chrome", json.contains("Picked up"))
            }
        }
        assertEquals("one UNKNOWN scrub per click", 6L, stats.unknownCustomerScrubCount)
    }

    @Test
    fun `structured lines keep their lead-in and the return line keeps its store on a tapped node`() {
        val node = UiNode(
            isClickable = true,
            children = listOf(
                UiNode(text = "For Riley S • Sample Thai Kitchen"),
                UiNode(text = "Contact Riley S"),
                UiNode(text = "Return Riley S to Sample Market"),
            ),
        )
        val json = click(node)
        assertFalse(json.contains("Riley"))
        assertTrue(json.contains("For [redacted]"))
        assertTrue(json.contains("Contact [redacted]"))
        assertTrue(json.contains("Return [redacted] to Sample Market"))
    }

    @Test
    fun `tapped chrome, a store name, times, distances and counts stay`() {
        val chrome = listOf(
            "Accept", "Go online", "Sample Taco House", "12 min (3.4 mi)", "9 items", "Help & Support", "Order 4F7A2",
            "View order details", "Shop & Deliver",
        )
        for (label in chrome) {
            val json = click(UiNode(text = label, isClickable = true))
            assertTrue("'$label' must stay", json.contains(label))
        }
        assertEquals("nothing was scrubbed", 0L, stats.unknownCustomerScrubCount)
    }

    @Test
    fun `the name scan is click-only - screen chrome of the same shape stays (#1703)`() {
        val json = screen(UiNode(children = listOf(UiNode(text = "Fuel up at Circle K"), UiNode(text = "Aisle 4 - Section B5"))))
        assertTrue(json.contains("Fuel up at Circle K"))
        assertTrue(json.contains("Aisle 4 - Section B5"))
        assertEquals(0L, stats.unknownCustomerScrubCount)
    }

    @Test
    fun `lone address lines mask on UNKNOWN screen and click envelopes (#1671, #1703)`() {
        val lines = listOf(
            "4821 Sampleview Dr",
            "Sample Street, Sampleton, TX, USA",
            "Sample Rd & Example Ln, Sampleton",
        )
        val screenJson = screen(UiNode(children = lines.map { UiNode(text = it) } + UiNode(text = "Trip Details")))
        val clickJson = click(UiNode(isClickable = true, children = lines.map { UiNode(text = it) }))
        for (json in listOf(screenJson, clickJson)) {
            for (secret in listOf("Sampleview", "Sample Street", "Example Ln")) assertFalse("'$secret' persisted", json.contains(secret))
        }
        assertTrue(screenJson.contains("Trip Details"))
        assertEquals(2L, stats.unknownCustomerScrubCount)
    }

    private companion object {
        const val PKG = "com.ubercab.driver"
    }
}
