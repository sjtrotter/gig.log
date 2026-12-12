package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

/**
 * #1734: a Compose offer card whose store line has no address under it (DoorDash 8.109.11, 2026-11-30) classifies
 * `offer_popup`. Branch 1 used to require a merchant holder followed by a ZIP-bearing address sibling, so both frames
 * of this card fell to UNKNOWN. Committed fixtures only.
 */
class DoorDashOfferNoAddressTest {

    @Test
    fun `a card with no store address line is an offer with its pay, distance and stops`() {
        for (file in FRAMES) {
            val tree = load(file)
            require(tree.findNode { it.text == "2 stops (5.3 mi) • 22 min" } != null) { "$file lost its route line" }
            val match = requireNotNull(TestRulesetFactory.screenRuleset.matchFirst(tree)) { "$file fell to UNKNOWN" }
            assertEquals(file, "doordash.screen.offer_popup", match.ruleId)

            val offer = (ParsedFieldsFactory.create(match.shape, match.fields) as ParsedFields.OfferFields).parsedOffer
            assertEquals(file, 9.45, requireNotNull(offer.payAmount), 0.0001)
            assertEquals(file, 5.3, requireNotNull(offer.distanceMiles), 0.0001)
            assertEquals(file, 22L, offer.timeToCompleteMinutes)
            assertEquals(file, 1, offer.dropoffCount)
            assertEquals(file, listOf("San Poke"), offer.orders.map { it.storeName })
            assertNotNull(file, offer.initialCountdownSeconds)
        }
    }

    private fun load(name: String): UiNode {
        val file = File("src/test/resources/$OFFER_DIR$name")
        require(file.isFile) { "Missing snapshot: ${file.absolutePath}" }
        return TestResourceLoader.loadNode(file)
    }

    private companion object {
        const val OFFER_DIR = "snapshots/offer_popup/"
        val FRAMES = listOf(
            "2026-11-30_18-33-58-958__doordash__accessibility.window__UNKNOWN__77369f.json",
            "2026-11-30_18-33-59-238__doordash__accessibility.window__UNKNOWN__262b4c.json",
        )
    }
}
