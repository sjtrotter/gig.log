package cloud.trotter.log.gig.domain.privacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1320 — the structured `For <customer> • <store>` / `For <customer> by <h:mm>` detector and its intake reader. */
class CustomerAttributionTest {

    @Test
    fun `the bullet and due-time shapes are attributions, whatever the name looks like`() {
        for (line in listOf(
            "For Riley P • Sample Thai Kitchen",
            "For Jane D. • H-E-B",
            "For José • H-E-B",
            "For Zoë Ó • Café Olé",
            "FOR RILEY P • SAMPLE GROCERY",
            "for riley • sample grocery",
            "For John by 12:28",
            "For Jane D by 12:35",
            "For Ana by 7:45 PM",
            "For Ana by 7:45pm",
            "For Ana  by 7:45 p.m.",
        )) {
            assertTrue(line, CustomerAttribution.isRawAttribution(line))
            assertEquals(line, line.substring(0, 4) + MaskTokens.REDACTED, CustomerAttribution.mask(line))
        }
    }

    @Test
    fun `a bare For, chrome sentences and rule output are not attributions`() {
        for (line in listOf(
            "For ",
            "For",
            "For the next 3 days",
            "For loose produce, scan barcode/PLUs to validate items then bag and label at weigh station",
            "For orders placed by Friday",
            "For Riley by tonight",
            "For Riley by 12:28 tomorrow",
            "For Riley P •",
            "For Riley P •   ",
            "For  • H-E-B",
            "For [redacted] • Sukhothai Restaurant",
            "For [redacted:ab12] • H-E-B",
            "For [redacted:96d9]",
            "For [redacted] by 12:28",
            "Forever • Sample Store",
            "Pickup for Riley P • H-E-B",
        )) {
            assertFalse(line, CustomerAttribution.isRawAttribution(line))
            assertEquals(line, line, CustomerAttribution.mask(line))
        }
    }

    @Test
    fun `the intake lead-in owner keeps For on an attribution and nowhere else`() {
        assertEquals("For ", PiiShapes.customerLeadIn("For Riley P • Sample Thai Kitchen"))
        assertEquals("For ", PiiShapes.customerLeadIn("For John by 12:28"))
        assertNull(PiiShapes.customerLeadIn("For the next 3 days"))
        assertNull(PiiShapes.customerLeadIn("For [redacted] • Sukhothai Restaurant"))
        assertEquals("an unconditional lead-in still wins", "Pickup for ", PiiShapes.customerLeadIn("Pickup for Riley P • H-E-B"))
        assertEquals(
            "the For lead-in is not a gated-map key, so the census authoring mirror is unchanged",
            setOf("Return ", "Contact "),
            PiiShapes.GATED_NAME_PREFIXES.keys,
        )
    }

    @Test
    fun `the Contact gate is the name shape on the whole tail`() {
        assertTrue(PiiShapes.isContactNameTail("Riley P"))
        assertTrue(PiiShapes.isContactNameTail("José R."))
        assertFalse(PiiShapes.isContactNameTail("support"))
        assertFalse(PiiShapes.isContactNameTail("Customer"))
        assertFalse(PiiShapes.isContactNameTail("[redacted:ab12]"))
    }
}
