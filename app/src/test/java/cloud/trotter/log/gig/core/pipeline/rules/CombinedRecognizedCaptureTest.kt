package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.schema.UiNodeSchema
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * #1320 — a COMBINED frame: an overlay inflated over a surface whose rule out-ranks the overlay's own. Only the
 * winning rule's `redact` runs, so the overlay's customer slots used to ship as the winner left them. The
 * recognized-frame belt (`CustomerTextMarkers.scrubRecognized`) runs after the winner's redact on every recognized
 * screen envelope and every click whose screen a rule recognized.
 *
 * Each case is a base surface ([Base]: `dropoff_navigation` 61, `dropoff_pre_arrival` 73, `dropoff_handoff` 64) with one
 * overlay shape from the issue's table appended ([Overlay]). Through the production ruleset and the real
 * [CaptureWriter]: the base rule still wins with the same parse output, and neither the screen envelope nor a click
 * envelope on the overlay (recognized or UNKNOWN) carries an injected customer value, while the overlay's chrome stays.
 * Every value is invented.
 */
@RunWith(Parameterized::class)
class CombinedRecognizedCaptureTest(
    private val name: String,
    private val base: Base,
    private val overlay: Overlay,
) {

    class Base(val label: String, val ruleId: String, val nodes: List<UiNode>)

    class Overlay(val label: String, val nodes: List<UiNode>, val secrets: List<String>, val chrome: List<String>)

    private class RecordingBus : CaptureBus {
        val envelopes = mutableListOf<String>()
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String? { envelopes += envelopeJson; return captureId }
    }

    private val ruleset = TestRulesetFactory.screenRuleset

    private val redaction = object : ScreenRedactionSource {
        override fun redactFor(ruleId: String): CompiledRedact? = ruleset.ruleById(ruleId)?.redact
    }

    private val overlayBlock: UiNode = UiNode(className = "android.widget.LinearLayout", children = overlay.nodes)

    private fun frame(withOverlay: Boolean): UiNode = UiNode(
        className = "android.widget.FrameLayout",
        children = base.nodes + if (withOverlay) listOf(overlayBlock) else emptyList(),
    ).restoreParents()

    private fun screenEnvelope(tree: UiNode, match: RuleMatchResult): String {
        val bus = RecordingBus()
        CaptureWriter(bus, PipelineStats()).captureScreen(
            Observation.Screen(
                timestamp = 1_000L, captureId = null, ruleId = match.ruleId, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = match.intent,
            ),
            PipelineEvent.Screen(
                timestamp = 1_000L, tree = tree,
                snapshot = TreeSnapshot(tree = tree, packageName = PKG),
                packageName = PKG,
            ),
            redaction,
        )
        return bus.envelopes.single()
    }

    private fun clickEnvelope(match: RuleMatchResult, recognizedClick: Boolean): String {
        val bus = RecordingBus()
        CaptureWriter(bus, PipelineStats()).captureClick(
            Observation.Click(
                timestamp = 1_000L, captureId = null,
                ruleId = if (recognizedClick) "doordash.click.combined_overlay" else null,
                metadata = ReplayMetadata.EMPTY, flow = null, modeHint = null, parsed = ParsedFields.None,
                target = if (recognizedClick) "combined_overlay_tap" else UNKNOWN_TARGET,
            ),
            PipelineEvent.Click(timestamp = 1_000L, node = overlayBlock, packageName = PKG),
            screenTarget = match.intent,
            screenRuleId = match.ruleId,
            screenRedaction = redaction,
        )
        return bus.envelopes.single()
    }

    private fun winner(tree: UiNode): RuleMatchResult {
        val match = ruleset.matchFirst(tree, platformWire = "doordash")
        assertNotNull("$name: the frame must be recognized", match)
        return match!!
    }

    /** Only the payload is read: the envelope's random capture id could contain a digit secret by chance. */
    private fun assertClean(what: String, envelope: String) {
        val payload = Json.parseToJsonElement(envelope).jsonObject.getValue("payload").toString()
        for (secret in overlay.secrets) assertFalse("$what: '$secret' persisted", payload.contains(secret))
        for (kept in overlay.chrome) assertTrue("$what: chrome '$kept' must stay", payload.contains(kept))
    }

    @Test
    fun `the base rule still wins the combined frame and parses the same`() {
        val alone = winner(frame(withOverlay = false))
        val combined = winner(frame(withOverlay = true))
        assertEquals(base.ruleId, alone.ruleId)
        assertEquals("${overlay.label}: the winner moved", base.ruleId, combined.ruleId)
        assertEquals("${overlay.label}: the parse moved", alone.fields, combined.fields)
    }

    @Test
    fun `the screen envelope carries no overlay customer value`() {
        val tree = frame(withOverlay = true)
        val source = UiNodeSchema.serialize(tree)
        for (secret in overlay.secrets) assertTrue("teeth: the frame carries '$secret'", source.contains(secret))
        assertClean("${base.label} + ${overlay.label} screen", screenEnvelope(tree, winner(tree)))
    }

    @Test
    fun `a recognized click on the overlay carries no overlay customer value`() {
        assertClean("${overlay.label} recognized click", clickEnvelope(winner(frame(withOverlay = true)), recognizedClick = true))
    }

    @Test
    fun `an UNKNOWN click on the recognized screen carries no overlay customer value`() {
        assertClean("${overlay.label} UNKNOWN click", clickEnvelope(winner(frame(withOverlay = true)), recognizedClick = false))
    }

    companion object {
        private const val PKG = "com.doordash.driverapp"

        private fun tv(text: String, id: String? = null) =
            UiNode(className = "android.widget.TextView", text = text, viewIdResourceName = id?.let { "$PKG:id/$it" })

        private val BASES = listOf(
            Base(
                "navigation sheet (61)", "doordash.screen.dropoff_navigation",
                listOf(tv("Deliver to Riley P", "bottom_sheet_task_title"), tv("Directions")),
            ),
            Base(
                "drop-off card (73)", "doordash.screen.dropoff_pre_arrival",
                listOf(tv("Deliver to Riley P"), tv("Directions"), tv("Deliver by 7:45 PM")),
            ),
            Base(
                "handoff steps (64)", "doordash.screen.dropoff_handoff",
                listOf(
                    UiNode(
                        className = "android.widget.FrameLayout",
                        viewIdResourceName = "$PKG:id/drop_off_workflow_host_fragment",
                        children = listOf(tv("Hand it to customer"), tv("Continue", "textView_prism_button_title")),
                    ),
                ),
            ),
        )

        private val OVERLAYS = listOf(
            Overlay(
                "issue-sheet attribution header (113, 114, 133)",
                listOf(tv("What's the issue?"), tv("For Avery Q • Sample Thai Kitchen")),
                secrets = listOf("Avery Q", "Sample Thai Kitchen"),
                chrome = listOf("What's the issue?", "For [redacted"),
            ),
            Overlay(
                "first-name and Unicode attributions",
                listOf(tv("For Zoë • Café Olé"), tv("FOR JOSÉ by 8:15 PM")),
                secrets = listOf("Zoë", "Café", "JOSÉ"),
                chrome = listOf("For [redacted", "FOR [redacted"),
            ),
            Overlay(
                "stacked-order picker row",
                listOf(tv("Select an Order", "header"), tv("Sample Wing Bar", "restaurant_name"), tv("For Mateo by 12:28", "instructions")),
                secrets = listOf("Mateo"),
                chrome = listOf("Select an Order", "Sample Wing Bar"),
            ),
            Overlay(
                "customer-unavailable Contact step (161)",
                listOf(
                    tv("Contact Avery Q", "step_title"),
                    tv("Contact support", "step_title"),
                    tv("Contact Customer", "contact_cx_step_title"),
                ),
                secrets = listOf("Avery Q"),
                chrome = listOf("Contact support", "Contact Customer"),
            ),
            Overlay(
                "customer ids under the overlays (161, 162)",
                listOf(
                    tv("Avery Q", "customer_name"),
                    tv("Avery Q", "order_cx_name"),
                    tv("Blair K", "gift_recipient_name"),
                    tv("Apt/Suite: 4417", "bottom_sheet_subpremise_line"),
                    tv("Avery", "tvTitle"),
                    tv("The gate is 2468", "tvLastMessage"),
                    UiNode(
                        className = "android.widget.EditText",
                        viewIdResourceName = "$PKG:id/message_input",
                        text = "running five minutes late",
                    ),
                ),
                secrets = listOf("Avery", "Blair K", "4417", "2468", "five minutes"),
                chrome = emptyList(),
            ),
            Overlay(
                "composite chat boxes, draft in a child",
                listOf(
                    UiNode(
                        className = "android.widget.EditText",
                        viewIdResourceName = "$PKG:id/message_input",
                        hintText = "Message",
                        children = listOf(tv("Quinn Smith wants oat milk")),
                    ),
                    UiNode(
                        className = "android.view.View",
                        viewIdResourceName = "$PKG:id/message_input",
                        children = listOf(UiNode(className = "android.view.View", children = listOf(tv("leave it by the blue gate")))),
                    ),
                ),
                secrets = listOf("Quinn Smith", "oat milk", "blue gate"),
                chrome = emptyList(),
            ),
            Overlay(
                "alcohol sheet lead-in (162)",
                listOf(tv("Read before handing over the order"), tv("Delivery for Avery Q")),
                secrets = listOf("Avery Q"),
                chrome = listOf("Read before handing over the order"),
            ),
            Overlay(
                "state-less city under a venue (143)",
                listOf(UiNode(className = "android.view.View", children = listOf(tv("Sample Family Clinic"), tv("Sampleton,  78200")))),
                secrets = listOf("Sample Family Clinic", "78200"),
                chrome = emptyList(),
            ),
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): Collection<Array<Any>> =
            BASES.flatMap { b -> OVERLAYS.map { o -> arrayOf<Any>("${b.label} + ${o.label}", b, o) } }
    }
}
