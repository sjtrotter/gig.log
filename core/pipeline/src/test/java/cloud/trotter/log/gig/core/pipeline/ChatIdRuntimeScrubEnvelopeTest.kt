package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.core.pipeline.rules.NoRedaction
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.ParsedFields
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1160 reviews TT1, ZZ1, ZZ2 — envelope-level regression through the real `CaptureWriter.captureScreen`
 * with a RECORDING bus: on an UNKNOWN frame the chat header `tvTitle` and the chat preview `tvLastMessage`
 * are ALWAYS masked — whatever the value's shape, and in every serialized field.
 */
class ChatIdRuntimeScrubEnvelopeTest {

    private class RecordingBus : CaptureBus {
        val envelopes = mutableListOf<String>()
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String? { envelopes += envelopeJson; return captureId }
    }

    private val bus = RecordingBus()
    private val writer = CaptureWriter(bus, PipelineStats())

    private fun capture(vararg nodes: UiNode): String {
        val tree = UiNode(className = "android.widget.LinearLayout", children = nodes.toList()).restoreParents()
        writer.captureScreen(
            Observation.Screen(
                timestamp = 1_000L, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
            ),
            PipelineEvent.Screen(
                timestamp = 1_000L,
                tree = tree,
                snapshot = TreeSnapshot(tree = tree, packageName = "com.doordash.driverapp"),
                packageName = "com.doordash.driverapp",
            ),
            NoRedaction,
        )
        return bus.envelopes.last()
    }

    @Test
    fun `the chat header and the chat preview are masked`() {
        val envelope = capture(
            UiNode(className = "android.widget.TextView", viewIdResourceName = "com.doordash.driverapp:id/tvTitle", text = "Riley"),
            UiNode(className = "android.widget.TextView", viewIdResourceName = "com.doordash.driverapp:id/tvLastMessage", text = "My gate code is 2468"),
        )
        assertTrue(envelope, !envelope.contains("Riley"))
        assertTrue(envelope, !envelope.contains("2468"))
    }

    @Test
    fun `a chrome sheet title under tvTitle is masked too - the accepted recall cost, ADR residual 11 (review ZZ1)`() {
        val chrome = capture(
            UiNode(className = "android.widget.TextView", viewIdResourceName = "com.doordash.driverapp:id/tvTitle", text = "Pick up order"),
        )
        assertTrue(chrome, !chrome.contains("Pick up order"))
    }

    @Test
    fun `non-Latin and particle names under tvTitle are masked (review ZZ1)`() {
        listOf("李明", "محمد", "de la Cruz", "Riley S.", "Mary Jo", "RILEY S").forEach { header ->
            val envelope = capture(
                UiNode(className = "android.widget.TextView", viewIdResourceName = "com.doordash.driverapp:id/tvTitle", text = header),
            )
            assertTrue("$header: $envelope", !envelope.contains(header))
            assertTrue("$header: $envelope", envelope.contains("[redacted]"))
        }
    }

    @Test
    fun `a tvTitle carrying its name only in stateDescription is fully masked (review ZZ2)`() {
        val envelope = capture(
            UiNode(
                className = "android.widget.TextView",
                viewIdResourceName = "com.doordash.driverapp:id/tvTitle",
                text = null,
                contentDescription = null,
                stateDescription = "Riley Smith",
            ),
        )
        assertTrue(envelope, !envelope.contains("Riley"))
        assertTrue(envelope, !envelope.contains("Smith"))
        assertTrue(envelope, envelope.contains("[redacted]"))
    }

    @Test
    fun `a tag char and a combining mark cannot hide a sensitive keyword from the capture (review WW1)`() {
        val before = bus.envelopes.size
        val tree = UiNode(className = "android.widget.LinearLayout", children = listOf(
            UiNode(className = "android.widget.TextView", text = "Vis\uDB40\uDC20a\u200D\u0301 ending 6222"),
        )).restoreParents()
        writer.captureScreen(
            Observation.Screen(
                timestamp = 1_000L, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
            ),
            PipelineEvent.Screen(
                timestamp = 1_000L, tree = tree,
                snapshot = TreeSnapshot(tree = tree, packageName = "com.doordash.driverapp"),
                packageName = "com.doordash.driverapp",
            ),
            NoRedaction,
        )
        assertTrue("the sensitive frame must be dropped", bus.envelopes.size == before)
    }

    private fun captureClick(node: UiNode, recognized: Boolean = false, screenRuleId: String? = null): String {
        writer.captureClick(
            Observation.Click(
                timestamp = 1_000L, captureId = null,
                ruleId = if (recognized) "doordash.click.test" else null,
                metadata = ReplayMetadata.EMPTY, flow = null, modeHint = null, parsed = ParsedFields.None,
                target = if (recognized) "chat_conversation" else UNKNOWN_TARGET,
            ),
            PipelineEvent.Click(timestamp = 1_000L, node = node, packageName = "com.doordash.driverapp"),
            screenTarget = screenRuleId?.let { "chat_conversation" },
            screenRuleId = screenRuleId,
            screenRedaction = NoRedaction,
        )
        return bus.envelopes.single()
    }

    @Test
    fun `an UNKNOWN message_input click persists a mask instead of the draft (#919)`() {
        val draft = "they only had one of the juice boxes in stock"
        val envelope = captureClick(UiNode(
            className = "android.widget.EditText",
            viewIdResourceName = "com.doordash.driverapp:id/message_input",
            text = draft,
            isClickable = true,
        ))
        assertTrue(envelope, envelope.contains("[redacted]"))
        assertTrue(envelope, !envelope.contains(draft))
    }

    @Test
    fun `an UNKNOWN id-less EditText click persists a mask instead of the draft (#919)`() {
        val draft = "they only had one of the juice boxes in stock"
        val envelope = captureClick(UiNode(
            className = "android.widget.EditText",
            text = draft,
            isClickable = true,
        ))
        assertTrue(envelope, envelope.contains("[redacted]"))
        assertTrue(envelope, !envelope.contains(draft))
    }

    @Test
    fun `a recognized EditText click under a SCREEN rule keeps that rule's authority (NoRedaction here) (#919)`() {
        val draft = "they only had one of the juice boxes in stock"
        val envelope = captureClick(UiNode(
            className = "android.widget.EditText",
            text = draft,
            isClickable = true,
        ), recognized = true, screenRuleId = "doordash.screen.chat_conversation")
        assertTrue(envelope, envelope.contains(draft))
        assertTrue(envelope, !envelope.contains("[redacted]"))
    }

    @Test
    fun `a message_input click under a SCREEN rule is masked by its id when the rule left it raw (#1320)`() {
        val draft = "they only had one of the juice boxes in stock"
        val envelope = captureClick(UiNode(
            className = "android.widget.EditText",
            viewIdResourceName = "com.doordash.driverapp:id/message_input",
            text = draft,
            isClickable = true,
        ), recognized = true, screenRuleId = "doordash.screen.chat_conversation")
        assertTrue(envelope, !envelope.contains(draft))
        assertTrue(envelope, envelope.contains("[redacted]"))
    }

    @Test
    fun `a text-marker hit on a no-screen-rule click does not switch the input scrub off (#919, Astra r2 P1)`() {
        val draft = "they only had one of the juice boxes in stock"
        val envelope = captureClick(UiNode(
            className = "android.widget.EditText",
            text = draft,
            contentDescription = "Deliver to Morgan",
            isClickable = true,
        ), recognized = true, screenRuleId = null)
        assertTrue(envelope, !envelope.contains(draft))
        assertTrue(envelope, !envelope.contains("Morgan"))
    }

    @Test
    fun `the input scrub runs on the ORIGINAL tree - a marker hit in text cannot hide a draft in another field (#919, Astra r3 P1)`() {
        val envelope = captureClick(UiNode(
            className = "android.widget.EditText",
            text = "Deliver to Morgan",
            tooltipText = "Riley Smith",
            isClickable = true,
        ), recognized = true, screenRuleId = null)
        assertTrue(envelope, !envelope.contains("Morgan"))
        assertTrue(envelope, !envelope.contains("Riley"))
    }

    @Test
    fun `a recognized EditText click with NO screen rule masks the input - nothing vetted its text (#919, fable review)`() {
        val draft = "they only had one of the juice boxes in stock"
        val envelope = captureClick(UiNode(
            className = "android.widget.EditText",
            text = draft,
            isClickable = true,
        ), recognized = true, screenRuleId = null)
        assertTrue(envelope, envelope.contains("[redacted]"))
        assertTrue(envelope, !envelope.contains(draft))
    }
}
