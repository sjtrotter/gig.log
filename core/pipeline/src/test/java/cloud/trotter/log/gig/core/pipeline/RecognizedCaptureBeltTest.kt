package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.CustomerTextMarkers.BeltReason
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1320 — [CustomerTextMarkers.scrubRecognized], the belt that runs on a recognized envelope after the winning
 * rule's redact. The envelope trees here stand in for a rule's output: a hashed or kept-prefix mask is what the rule
 * wrote, a raw value is what it left.
 */
class RecognizedCaptureBeltTest {

    private fun id(suffix: String) = "com.doordash.driverapp:id/$suffix"

    private fun leaf(text: String?, idSuffix: String? = null) = UiNode(text = text, viewIdResourceName = idSuffix?.let { id(it) })

    private fun root(vararg children: UiNode) = UiNode(className = "android.widget.FrameLayout", children = children.toList())

    private fun belt(tree: UiNode) = CustomerTextMarkers.scrubRecognized(tree, tree)

    private fun texts(node: UiNode): List<String?> = listOf(node.text) + node.children.flatMap(::texts)

    @Test
    fun `a raw value under a runtime id is plain-masked, a rule's hash on it stays byte-for-byte`() {
        val tree = root(
            leaf("Avery Q", "customer_name"),
            leaf("[redacted:ab12]", "user_name"),
            leaf("Apt/Suite: [redacted]", "address_subpremise_line"),
            leaf("Deliver to [redacted:cd34]", "customer_name"),
        )
        val out = belt(tree)
        assertEquals(listOf(null, "[redacted]", "[redacted:ab12]", "Apt/Suite: [redacted]", "Deliver to [redacted:cd34]"), texts(out.tree))
        assertEquals(setOf(BeltReason.NAME_ID), out.reasons)
    }

    @Test
    fun `a raw companion field beside a rule's hash is masked, absent fields stay absent`() {
        val tree = root(
            UiNode(viewIdResourceName = id("user_name"), text = "[redacted:ab12]", stateDescription = "Riley P, gate 2468"),
        )
        val node = belt(tree).tree.children.single()
        assertEquals("[redacted:ab12]", node.text)
        assertEquals("[redacted]", node.stateDescription)
        assertNull(node.contentDescription)
        assertNull(node.paneTitle)
        assertNull(node.uniqueId)
    }

    @Test
    fun `an attribution line keeps For and masks the rest, whatever the name looks like`() {
        val lines = listOf("For Riley P • Sample Thai Kitchen", "For Zoë • Café Olé", "FOR JOSÉ by 7:45 PM", "For Mateo by 12:28")
        val out = belt(root(*lines.map { leaf(it) }.toTypedArray()))
        assertEquals(listOf(null, "For [redacted]", "For [redacted]", "FOR [redacted]", "For [redacted]"), texts(out.tree))
        assertEquals(setOf(BeltReason.ATTRIBUTION), out.reasons)
    }

    @Test
    fun `chrome that opens with For, and a rule's own For output, are left alone`() {
        val tree = root(
            leaf("For the next 3 days"),
            leaf("For loose produce, scan barcode/PLUs to validate items then bag and label at weigh station"),
            leaf("For [redacted:96d9]"),
            leaf("For [redacted] • Sukhothai Restaurant"),
            leaf("For orders placed by Friday"),
            leaf("For Riley P •"),
        )
        val out = belt(tree)
        assertSame(tree, out.tree)
        assertTrue(out.reasons.isEmpty())
    }

    @Test
    fun `a Contact title with a name masks, the chrome rows stay`() {
        val tree = root(
            leaf("Contact Riley P", "step_title"),
            leaf("Contact support", "step_title"),
            leaf("Contact Customer", "contact_cx_step_title"),
            leaf("Contact [redacted:ab12]", "step_title"),
        )
        val out = belt(tree)
        assertEquals(listOf(null, "Contact [redacted]", "Contact support", "Contact Customer", "Contact [redacted:ab12]"), texts(out.tree))
        assertEquals(setOf(BeltReason.CONTACT), out.reasons)
    }

    @Test
    fun `the venue line above a state-less city is selected on the original tree, after the rule masked the city`() {
        val original = root(UiNode(children = listOf(leaf("Sample Family Clinic"), leaf("Sampleton,  78200"))))
        val ruleOutput = root(UiNode(children = listOf(leaf("Sample Family Clinic"), leaf("[redacted]"))))
        val out = CustomerTextMarkers.scrubRecognized(original, ruleOutput)
        assertEquals(listOf(null, null, "[redacted]", "[redacted]"), texts(out.tree))
        assertEquals(setOf(BeltReason.VENUE), out.reasons)
    }

    @Test
    fun `the venue pair masks its raw city line too, keeps a hashed venue, and skips an id-bearing line above`() {
        val tree = root(
            UiNode(children = listOf(leaf("Pickup from Sample Store", "store_header"), leaf("5510 Sample Road, Sampleton, 78240 TX"))),
            UiNode(children = listOf(leaf("[redacted:ab12]"), leaf("Sampleton, 78200"))),
        )
        val out = belt(tree)
        assertEquals(
            listOf(null, null, "Pickup from Sample Store", "5510 Sample Road, Sampleton, 78240 TX", null, "[redacted:ab12]", "[redacted]"),
            texts(out.tree),
        )
        assertEquals(setOf(BeltReason.VENUE), out.reasons)
    }

    @Test
    fun `a reused id such as user_name holding a merchant masks under the quiet reason`() {
        val reused = belt(root(leaf("Pickup from Sample Store", "user_name")))
        assertEquals(setOf(BeltReason.ID), reused.reasons)
        assertEquals(listOf(null, "[redacted]"), texts(reused.tree))
    }

    @Test
    fun `a text input is not judged here - the rule keeps its authority over it`() {
        val tree = root(UiNode(className = "android.widget.EditText", isEditable = true, text = "running five minutes late"))
        assertSame(tree, belt(tree).tree)
    }

    @Test
    fun `a message_input owns its subtree - a draft in a child is masked, exact masks and nulls kept`() {
        val tree = root(
            UiNode(
                className = "android.widget.EditText",
                viewIdResourceName = id("message_input"),
                hintText = "Message",
                children = listOf(
                    UiNode(className = "android.widget.TextView", text = "Quinn Smith wants oat milk"),
                    UiNode(className = "android.widget.TextView", text = "[redacted]", contentDescription = "Typed [redacted]"),
                ),
            ),
            leaf("Send"),
        )
        val out = belt(tree)
        val box = out.tree.children[0]
        assertEquals("[redacted]", box.hintText)
        assertNull(box.text)
        assertEquals(listOf("[redacted]", "[redacted]"), box.children.map { it.text })
        assertEquals("a typed trailing mask is user text", "[redacted]", box.children[1].contentDescription)
        assertEquals("Send", out.tree.children[1].text)
        assertEquals(setOf(BeltReason.ID), out.reasons)
    }

    @Test
    fun `an input subtree a rule already owned (#1228) passes through unchanged`() {
        val owned = root(
            UiNode(
                className = "android.widget.EditText",
                viewIdResourceName = id("message_input"),
                text = "[redacted]",
                hintText = "[redacted]",
                children = listOf(UiNode(className = "android.widget.TextView", text = "[redacted]")),
            ),
        )
        val out = belt(owned)
        assertSame(owned, out.tree)
        assertTrue(out.reasons.isEmpty())
    }
}
