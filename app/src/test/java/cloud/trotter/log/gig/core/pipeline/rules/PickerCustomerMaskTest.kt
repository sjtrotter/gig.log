package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.capture.schema.UiNodeSchema
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1217: the order picker's `For <name> by <h:mm>` row keys its customer on the name. The rule's `stripSuffixRegex`
 * drops the due time from the hash preimage, so a first-name-only row shares the pickup card's hex and no longer
 * reads "by" as a last initial. The expected hexes are fixed: the first four hex of sha256 over the canonical key.
 */
class PickerCustomerMaskTest {

    private val picker = TestRulesetFactory.screenRuleset.ruleById("doordash.screen.pickup_order_picker")!!

    private fun row(text: String): String =
        picker.redact.apply(UiNode(viewIdResourceName = "com.doordash.driverapp:id/instructions", text = text)).text!!

    private fun pickupCard(name: String): String =
        TestRulesetFactory.screenRuleset.ruleById("doordash.screen.pickup_arrival")!!.redact.apply(
            UiNode(viewIdResourceName = "com.doordash.driverapp:id/customer_name", text = name),
        ).text!!

    private fun instructionRows(node: UiNode): List<String> =
        listOfNotNull(node.text.takeIf { node.viewIdResourceName?.endsWith("instructions") == true }) +
            node.children.flatMap { instructionRows(it) }

    @Test
    fun `a first-name-only row keys on the name and joins the pickup card`() {
        assertEquals("sha256(\"john\")", "For [redacted:96d9]", row("For John by 12:28"))
        assertEquals("[redacted:96d9]", pickupCard("John"))
    }

    @Test
    fun `a first-name-only row no longer collides with a customer whose last initial is B`() {
        assertEquals("sha256(\"john b\")", "[redacted:c657]", pickupCard("John B"))
        assertNotEquals("For " + pickupCard("John B"), row("For John by 12:28"))
    }

    @Test
    fun `a two-word row keeps the hex it had before the strip`() {
        assertEquals("sha256(\"jane d\")", "For [redacted:0089]", row("For Jane D by 12:35"))
        assertEquals("[redacted:0089]", pickupCard("Jane D"))
    }

    @Test
    fun `the due time changes no customer token`() {
        val first = row("For John by 12:28")
        for (time in listOf("9:05", "11:59", "12:35")) {
            assertEquals(first, row("For John by $time"))
        }
    }

    @Test
    fun `the committed picker frame masks both rows to their customers' pickup-card hexes`() {
        val tree = TestResourceLoader.loadNode(
            File(
                "src/test/resources/snapshots/pickup_order_picker/" +
                    "2026-09-27_12-01-03-994__doordash__accessibility.window__pickup_order_picker__997c2d.json",
            ),
        )
        assertEquals(picker.id, TestRulesetFactory.screenRuleset.matchFirst(tree)?.ruleId)
        val masked = picker.redact.apply(tree.restoreParents())
        assertEquals(listOf("For " + pickupCard("John"), "For " + pickupCard("Jane D")), instructionRows(masked))
        val serialized = UiNodeSchema.serialize(masked)
        assertFalse(serialized.contains("John"))
        assertTrue(serialized.contains("Select an Order"))
    }
}
