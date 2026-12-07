package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.schema.UiNodeSchema
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #919 — the chat compose box on a RECOGNIZED chat frame, where the runtime UNKNOWN scrub never runs and
 * the rule's `redact` is the only control (Astra P2 of PR #1227): the box masks whether it renders under
 * its `message_input` id or id-less as a bare `EditText` inside the `inputChannelView` container.
 *
 * #1228: every input entry owns its subtree, so a composite input (a hint on the input, the draft in a child) and a
 * generic-class node that carries only the editable flag mask whole, on the screen and on a click that inherits it.
 */
class ChatComposeRedactionTest {

    private val draft = "Riley Smith wants oat milk"

    private fun chatFrame(input: UiNode): UiNode = UiNode(
        className = "android.widget.FrameLayout",
        children = listOf(
            UiNode(className = "android.widget.TextView", viewIdResourceName = "com.doordash.driverapp:id/textView_navBar_title", text = "Morgan"),
            UiNode(className = "android.widget.LinearLayout", viewIdResourceName = "com.doordash.driverapp:id/inputChannelView", children = listOf(input)),
        ),
    ).restoreParents()

    private fun masked(frame: UiNode): String {
        val winner = TestRulesetFactory.screenRuleset.matchFirst(frame)
        assertNotNull("the chat frame must be recognized", winner)
        assertEquals("doordash.screen.chat_conversation", winner!!.ruleId)
        return UiNodeSchema.serialize(TestRulesetFactory.screenRuleset.ruleById(winner.ruleId)!!.redact.apply(frame))
    }

    @Test
    fun `the id-bearing compose box masks on the recognized chat frame`() {
        val json = masked(chatFrame(UiNode(className = "android.widget.EditText", viewIdResourceName = "com.doordash.driverapp:id/message_input", text = draft)))
        assertFalse(json, json.contains(draft))
        assertTrue(json, json.contains("[redacted]"))
    }

    @Test
    fun `the id-less EditText compose box masks on the recognized chat frame (Astra P2)`() {
        val json = masked(chatFrame(UiNode(className = "android.widget.EditText", text = draft)))
        assertFalse(json, json.contains(draft))
        assertTrue(json, json.contains("[redacted]"))
    }

    @Test
    fun `an id-less AutoCompleteTextView compose box masks on the recognized chat frame (Astra r2)`() {
        val json = masked(chatFrame(UiNode(className = "android.widget.AutoCompleteTextView", text = draft)))
        assertFalse(json, json.contains(draft))
    }

    private val sendButton = UiNode(className = "android.widget.ImageButton", contentDescription = "Send")

    /** An id-less input whose hint sits on the parent and whose draft a child draws, in every field it carries. */
    private fun compositeInput(className: String = "android.widget.EditText", editable: Boolean = false) = UiNode(
        className = className,
        isEditable = editable,
        hintText = "Message",
        children = listOf(UiNode(className = "android.widget.TextView", text = draft, contentDescription = draft)),
    )

    private fun chatFrameWithSend(input: UiNode): UiNode = UiNode(
        className = "android.widget.FrameLayout",
        children = listOf(
            UiNode(className = "android.widget.TextView", viewIdResourceName = "com.doordash.driverapp:id/textView_navBar_title", text = "Morgan"),
            UiNode(
                className = "android.widget.LinearLayout",
                viewIdResourceName = "com.doordash.driverapp:id/inputChannelView",
                children = listOf(input, sendButton),
            ),
        ),
    ).restoreParents()

    @Test
    fun `a composite input masks its child draft and leaves its sibling and the original tree alone (#1228)`() {
        for (input in listOf(compositeInput(), compositeInput(className = "android.view.View", editable = true))) {
            val frame = chatFrameWithSend(input)
            val json = masked(frame)
            assertFalse(json, json.contains(draft))
            assertFalse("the input's hint masks with it: $json", json.contains("\"Message\""))
            assertTrue("the send button beside the input is untouched: $json", json.contains("\"Send\""))
            assertEquals("the original tree is not mutated", draft, frame.children[1].children[0].children[0].text)
        }
    }

    @Test
    fun `a generic-class node carrying only the editable flag masks on the recognized chat frame (#1228)`() {
        val json = masked(chatFrame(UiNode(className = "android.view.View", isEditable = true, text = draft)))
        assertFalse(json, json.contains(draft))
    }

    @Test
    fun `a composite input masks on the recognized chat list too (#1228)`() {
        val frame = UiNode(
            className = "android.widget.LinearLayout",
            children = listOf(
                UiNode(className = "android.widget.TextView", text = "Dasher"),
                UiNode(className = "android.widget.TextView", viewIdResourceName = "com.doordash.driverapp:id/textView_navBar_title", text = "Messages"),
                compositeInput(className = "android.view.View", editable = true),
            ),
        ).restoreParents()
        val winner = TestRulesetFactory.screenRuleset.matchFirst(frame)
        assertNotNull("the chat list must be recognized", winner)
        val json = UiNodeSchema.serialize(TestRulesetFactory.screenRuleset.ruleById(winner!!.ruleId)!!.redact.apply(frame))
        assertFalse(json, json.contains(draft))
    }

    /**
     * A RECOGNIZED click with a screen rule: the UNKNOWN input backstop and the unvetted-input scrub both stay off, so
     * the inherited screen redact is the only thing that can mask the draft.
     */
    @Test
    fun `a click on a composite input inherits the chat screen's subtree mask (#1228)`() {
        val envelopes = mutableListOf<String>()
        val bus = object : CaptureBus {
            override fun offer(
                captureId: String, source: String, classification: String?, platform: String,
                envelopeJson: String, contentHash: Int?,
            ): String { envelopes += envelopeJson; return captureId }
        }
        val ruleset = TestRulesetFactory.screenRuleset
        CaptureWriter(bus, PipelineStats()).captureClick(
            Observation.Click(
                timestamp = 1_000L, captureId = null, ruleId = "doordash.click.chat_input", metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = "chat_input",
            ),
            PipelineEvent.Click(timestamp = 1_000L, node = compositeInput(), packageName = "com.doordash.driverapp"),
            screenTarget = "chat_conversation",
            screenRuleId = "doordash.screen.chat_conversation",
            screenRedaction = object : ScreenRedactionSource {
                override fun redactFor(ruleId: String): CompiledRedact? = ruleset.ruleById(ruleId)?.redact
            },
        )
        val envelope = envelopes.single()
        assertFalse(envelope, envelope.contains(draft))
    }

    @Test
    fun `the customer's chat title still masks through the normalized name entry`() {
        val json = masked(chatFrame(UiNode(className = "android.widget.EditText", text = draft)))
        assertFalse(json, json.contains("Morgan"))
    }
}
