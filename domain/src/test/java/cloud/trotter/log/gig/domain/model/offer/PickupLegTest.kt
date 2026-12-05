package cloud.trotter.log.gig.domain.model.offer

import cloud.trotter.log.gig.domain.state.ParsedFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1729 — the store's address as the offer screen draws it: shape-checked, redacted in every print, one or none. */
class PickupLegTest {

    @Test
    fun `an address shape parses, labels and masks do not`() {
        assertEquals("300 Sample St", PickupAddress.parse("  300   Sample St ")!!.value)
        assertNotNull(PickupAddress.parse("12B Sample Ave"))
        for (raw in listOf(null, "", "   ", "Map Marker", "Google Map", "information", "[redacted:a220]", "[redacted]",
            "Sample St", "300", "300Sample St", "1 " + "x".repeat(80))) {
            assertNull("'$raw' is not an address", PickupAddress.parse(raw))
        }
    }

    @Test
    fun `the house number, street and cache key come from the address`() {
        val address = PickupAddress.parse("300 Sample  St")!!
        assertEquals("300", address.houseNumber)
        assertEquals("Sample St", address.street)
        assertEquals("300 sample st", address.cacheKey)
        assertEquals(address, PickupAddress.parse("300 Sample St"))
    }

    @Test
    fun `no print of an address, a leg or an offer's fields shows the street`() {
        val address = PickupAddress.parse("300 Sample St")!!
        val leg = PickupLeg(address)
        val fields = ParsedFields.OfferFields(parsedOffer = ParsedOffer(offerHash = "h", payAmount = 1.0), pickupLeg = leg)
        for (printed in listOf(address.toString(), leg.toString(), fields.toString(), "$fields")) {
            assertFalse(printed, printed.contains("Sample"))
            assertFalse(printed, printed.contains("300"))
        }
    }

    @Test
    fun `exactly one distinct address is used, none or two fail closed`() {
        assertEquals(PickupAddress.parse("300 Sample St"), PickupLeg.fromCandidates(listOf("300 Sample St", "Map Marker")).address)
        assertEquals("the same pin twice is one address", PickupAddress.parse("300 Sample St"),
            PickupLeg.fromCandidates(listOf("300 Sample St", " 300 Sample St")).address)
        val none = PickupLeg.fromCandidates(listOf("Map Marker", null, "[redacted:caf8]"))
        assertNull(none.address)
        assertFalse(none.ambiguous)
        val two = PickupLeg.fromCandidates(listOf("300 Sample St", "700 Sample St"))
        assertNull("two titled pins could be a store and a customer: nothing is sent", two.address)
        assertTrue(two.ambiguous)
    }

    @Test
    fun `the dedupe hash gains one bit only once the address is present`() {
        val offer = ParsedOffer(offerHash = "abc", payAmount = 12.05, distanceMiles = 3.4)
        val plain = ParsedFields.OfferFields(parsedOffer = offer)
        assertEquals("no leg: exactly as before", "abc".hashCode(), plain.dedupeHash())
        assertEquals("a leg without an address: as before", "abc".hashCode(),
            plain.copy(pickupLeg = PickupLeg(null)).dedupeHash())
        assertEquals("an ambiguous frame sends nothing and dedupes as before", "abc".hashCode(),
            plain.copy(pickupLeg = PickupLeg(null, ambiguous = true)).dedupeHash())
        val withAddress = plain.copy(pickupLeg = PickupLeg(PickupAddress.parse("300 Sample St")))
        assertNotEquals("the address frame passes the frame gate", plain.dedupeHash(), withAddress.dedupeHash())
        assertEquals("the presentation identity never moves", plain.presentationHash(), withAddress.presentationHash())
    }
}
