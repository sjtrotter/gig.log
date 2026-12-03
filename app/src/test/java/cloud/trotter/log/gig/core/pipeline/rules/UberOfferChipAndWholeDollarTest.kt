package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `uber.screen.offer` against the 2026-11-20 cards (#1700, #1701).
 *
 * - #1700: the "Must verify ID" chip renders above the store line and won the first-match store read, in both the
 *   display copy and the `orders[]` copy that feeds `presentationKey`. Two unrelated chip offers shared one key. Both
 *   lockstep exclusion lists now skip the board audit's chip vocabulary and the "1-5 bags" chip.
 * - #1701: a card whose pay renders whole-dollar ("$10") failed the require's cents-only pay arm and went UNKNOWN.
 *   The arm now also takes a whole-node whole-dollar figure. The sparse frame of the same card (pay and chips only,
 *   no Accept, no trip line, no store) stays UNKNOWN: it sits in the negative corpus.
 */
class UberOfferChipAndWholeDollarTest {

    private val ruleset get() = TestRulesetFactory.screenRuleset

    private fun fixture(folder: String, hash: String): UiNode {
        val dir = File("src/test/resources/snapshots/$folder")
        val name = dir.list().orEmpty().singleOrNull { it.endsWith("__$hash.json") }
            ?: error("fixture $folder/*__$hash.json is missing; this test's subject moved or was pruned")
        return TestResourceLoader.loadNode(File(dir, name))
    }

    private fun parse(node: UiNode): ParsedOffer {
        val match = ruleset.matchFirst(node, platformWire = WIRE)
            ?: throw AssertionError("classified UNKNOWN")
        assertEquals(OFFER_ID, match.ruleId)
        val fields = ParsedFieldsFactory.create(match.shape, match.fields) as? ParsedFields.OfferFields
            ?: throw AssertionError("not parsed as an offer: ${match.fields}")
        return fields.parsedOffer
    }

    private fun UiNode.withText(from: String, to: String): UiNode = copy(
        text = if (text == from) to else text,
        children = children.map { it.withText(from, to) },
    )

    @Test
    fun `the ID-check chip is skipped - each card reads its own store line`() {
        for ((hash, store) in listOf(LIQUOR to LIQUOR_STORE, BIG_BOX to BIG_BOX_STORE)) {
            val offer = parse(fixture(OFFER, hash))
            assertEquals("$hash: display store", store, offer.displayStoreText)
            assertEquals("$hash: the identity copy (orders[])", store, offer.orders.single().storeName)
        }
    }

    @Test
    fun `the two chip offers have different presentation keys`() {
        val a = parse(fixture(OFFER, LIQUOR)).presentationKey
        val b = parse(fixture(OFFER, BIG_BOX)).presentationKey
        assertNotNull(a)
        assertNotNull(b)
        assertNotEquals("two stores, two offers", a, b)
    }

    @Test
    fun `the chip cards keep their pay and miles`() {
        val liquor = parse(fixture(OFFER, LIQUOR))
        assertEquals(7.65, liquor.payAmount!!, 0.0)
        assertEquals(2.8, liquor.distanceMiles!!, 0.0)
        val bigBox = parse(fixture(OFFER, BIG_BOX))
        assertEquals(8.05, bigBox.payAmount!!, 0.0)
        assertEquals(4.9, bigBox.distanceMiles!!, 0.0)
    }

    @Test
    fun `every board-audit chip and a bag chip lose the store read, in both lists`() {
        // The fielded chip sits above the store, so each rewrite puts the chip text where "Must verify ID" was. A chip
        // that slipped one list would win that copy's first match.
        val base = fixture(OFFER, LIQUOR)
        for (chip in CHIPS) {
            val offer = parse(base.withText("Must verify ID", chip).restoreParents())
            assertEquals("$chip: display store", LIQUOR_STORE, offer.displayStoreText)
            assertEquals("$chip: identity store", LIQUOR_STORE, offer.orders.single().storeName)
        }
    }

    @Test
    fun `the chip arms are anchored - a store whose name carries a chip word still reads`() {
        val base = fixture(OFFER, LIQUOR)
        for (store in listOf("Starting Soon Pizza (Main St)", "Bags & Boxes (North)", "5 Bags Deli")) {
            val offer = parse(base.withText(LIQUOR_STORE, store).restoreParents())
            assertEquals(store, offer.displayStoreText)
            assertEquals(store, offer.orders.single().storeName)
        }
    }

    @Test
    fun `a whole-dollar card is an offer and its pay reads 10_00`() {
        val offer = parse(fixture(OFFER, WHOLE_DOLLAR))
        assertEquals(10.0, offer.payAmount!!, 0.0)
        assertEquals(13.1, offer.distanceMiles!!, 0.0)
        assertEquals(WHOLE_DOLLAR_STORE, offer.displayStoreText)
        assertEquals(WHOLE_DOLLAR_STORE, offer.orders.single().storeName)
    }

    @Test
    fun `the same card drawn with cents reads the same pay and identity`() {
        val whole = fixture(OFFER, WHOLE_DOLLAR)
        val cents = whole.withText("\$10", "\$10.00").restoreParents()
        val a = parse(whole)
        val b = parse(cents)
        assertEquals(a.payAmount!!, b.payAmount!!, 0.0)
        assertEquals(a.presentationKey, b.presentationKey)
    }

    @Test
    fun `the whole-dollar arm takes only a whole node - a dollar figure inside a line is no pay`() {
        val whole = fixture(OFFER, WHOLE_DOLLAR)
        for (line in listOf("Earn \$10 more", "\$10 off", "\$10+")) {
            val node = whole.withText("\$10", line).restoreParents()
            assertNotEquals("'$line' must not satisfy the pay require", OFFER_ID, ruleset.matchFirst(node, platformWire = WIRE)?.ruleId)
        }
    }

    @Test
    fun `the sparse frame of the whole-dollar card stays UNKNOWN`() {
        // Pay "$10", the Delivery/Exclusive/Guaranteed chips and the touch area, but no Accept, no trip line and no
        // store: the Accept/Match arm fails it whatever the pay shape. Minting an offer here would record one with no
        // store and no miles (over-match forges state).
        val sparse = fixture(NEGATIVE, SPARSE)
        assertNull(ruleset.matchFirst(sparse, platformWire = WIRE))
    }

    private companion object {
        const val WIRE = "uber"
        const val OFFER_ID = "uber.screen.offer"
        const val OFFER = "offer"
        const val NEGATIVE = "UNKNOWN/negative"

        const val LIQUOR = "0ce5b2"
        const val BIG_BOX = "39f31b"
        const val WHOLE_DOLLAR = "3d4bd8"
        const val SPARSE = "ed1bdf"

        const val LIQUOR_STORE = "Twin Liquors - Babcock/Huebner"
        const val BIG_BOX_STORE = "Walmart SAN ANTONIO #1198"
        const val WHOLE_DOLLAR_STORE = "Alamo Cafe (San Antonio)"

        val CHIPS = listOf(
            "Must verify ID", "Customer verification", "Standard bag required", "Takes longer to match",
            "Starting soon", "1-5 bags", "2 bags", "1 bag",
        )
    }
}
