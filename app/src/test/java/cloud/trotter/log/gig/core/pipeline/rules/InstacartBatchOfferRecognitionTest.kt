package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.PlatformAppVersions
import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.evaluation.EvaluationConfig
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluator
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.CountUnit
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OfferSurface
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File

/**
 * #1712 — Instacart's batch offer, recognized and parsed from the batch detail sheet (`instacart.screen.batch_offer`,
 * `matchers/rules-unbound/instacart.json5`, debug build only), pinned against the five fielded batches
 * (`snapshots/batch_offer/`: no tip, whole-dollar tip, cents tip, deliver-only, and first and settled frames), plus
 * #1732's sixth, whose total renders whole-dollar ("$15").
 *
 * - The sheet's id alone never matches: the empty `batch_acceptance_sheet` outlives the visit on list and offline
 *   frames. It takes "Accept" inside that sheet.
 * - Pay is the total only. The "Extra Earnings: +$N" badge is already inside the total, so it never changes pay.
 * - "Shop & deliver" is one SHOP_FOR_ITEMS order counted in items, not units; "Deliver only" is one PICKUP order.
 * - The card shows no time: the evaluator's own estimate is the only time the offer has (rules contract 2).
 * - The rule's own offerHash covers total, miles, type and size, so the first and the settled frame of a visit are
 *   one offer, and a badge or the map marker's address never splits one.
 * - The payment card page and the payout ledger are blocked by view id (synthetic trees: they never enter the corpus).
 */
class InstacartBatchOfferRecognitionTest {

    private val classifier = ObservationClassifier(
        mock<JsonRuleInterpreter> { on { generation } doReturn RuleGeneration(screens = TestRulesetFactory.screenRuleset) },
        mock<ReplayMetadataProvider> { on { current() } doReturn ReplayMetadata.EMPTY },
        PlatformAppVersions.NONE,
    )

    private fun snapshot(folder: String, hash: String): UiNode {
        val dir = File("src/test/resources/snapshots/$folder")
        val name = dir.list().orEmpty().singleOrNull { it.endsWith("__$hash.json") }
            ?: error("fixture $folder/*__$hash.json is missing; this test's subject moved or was pruned")
        return TestResourceLoader.loadNode(File(dir, name))
    }

    private fun batch(hash: String) = snapshot(BATCH, hash)

    private fun match(node: UiNode) = TestRulesetFactory.screenRuleset.matchFirst(node, platformWire = WIRE)

    private fun observe(node: UiNode): Observation.Screen = classifier.classify(
        PipelineEvent.Screen(
            timestamp = 1_000L,
            tree = node,
            snapshot = TreeSnapshot(node, packageName = PACKAGE),
            packageName = PACKAGE,
        ),
    )

    private fun offer(node: UiNode): ParsedOffer {
        val obs = observe(node)
        return (obs.parsed as? ParsedFields.OfferFields)?.parsedOffer
            ?: throw AssertionError("not parsed as an offer: ${obs.ruleId} ${obs.parsed}")
    }

    @Test
    fun `every batch detail frame is the batch offer, flow offer presented, mode online, card surface`() {
        BATCH_FRAMES.forEach { hash ->
            val result = match(batch(hash)) ?: throw AssertionError("$hash classified UNKNOWN")
            assertEquals(hash, BATCH_ID, result.ruleId)
            assertEquals(hash, Flow.OfferPresented, result.flow)
            assertEquals(hash, Mode.Online, result.modeHint)
            assertEquals(hash, OfferSurface.CARD, result.offerSurface)
            assertTrue(hash, result.targets.isEmpty())
            assertTrue(hash, result.effects.isEmpty())
        }
    }

    @Test
    fun `no list, offline or negative frame is a batch offer, the empty sheet included`() {
        var withSheet = 0
        for ((folder, hashes) in listOf(ONLINE to ONLINE_FRAMES, OFFLINE to OFFLINE_FRAMES, NEGATIVE to NEGATIVE_FRAMES)) {
            hashes.forEach { hash ->
                val node = snapshot(folder, hash)
                if (node.findAll { it.viewIdResourceName?.endsWith("batch_acceptance_sheet") == true }.isNotEmpty()) withSheet++
                assertNotEquals("$folder/$hash", BATCH_ID, match(node)?.ruleId)
            }
        }
        assertTrue("vacuity: the lingering empty sheet must be on the checked frames ($withSheet)", withSheet >= 3)
    }

    @Test
    fun `an Accept outside the batch sheet is not a batch offer`() {
        val tree = UiNode(
            className = "android.widget.FrameLayout",
            children = listOf(
                UiNode(className = "android.widget.FrameLayout", viewIdResourceName = "$ID_PREFIX/batch_acceptance_sheet_view", children = listOf(
                    UiNode(className = "android.widget.FrameLayout", viewIdResourceName = "$ID_PREFIX/batch_acceptance_sheet"),
                )),
                UiNode(className = "android.view.View", children = listOf(
                    UiNode(className = TEXT_VIEW, text = "\$22.37"),
                    UiNode(className = TEXT_VIEW, text = "13.7 mi"),
                    UiNode(className = TEXT_VIEW, text = "1 Shop & deliver"),
                    UiNode(className = TEXT_VIEW, text = "7 items (13 units)"),
                    UiNode(className = TEXT_VIEW, text = "Accept"),
                )),
            ),
        ).restoreParents()
        assertNotEquals(BATCH_ID, match(tree)?.ruleId)
    }

    @Test
    fun `a money TextView outside the sheet never becomes pay`() {
        val original = batch(BATCH2_SETTLED)
        val decoy = original.copy(
            children = listOf(UiNode(className = TEXT_VIEW, text = "\$99.99")) + original.children,
        ).restoreParents()
        assertEquals(BATCH_ID, match(decoy)?.ruleId)
        assertEquals(22.37, offer(decoy).payAmount!!, 0.0)
        assertEquals(offer(original).offerHash, offer(decoy).offerHash)
    }

    @Test
    fun `each batch parses its total, miles, order type and items`() {
        for ((hash, expected) in EXPECTED) {
            val parsed = offer(batch(hash))
            assertEquals(hash, expected.pay, parsed.payAmount!!, 0.0)
            assertEquals(hash, expected.miles, parsed.distanceMiles!!, 0.0)
            val order = parsed.orders.singleOrNull() ?: throw AssertionError("$hash: one order expected, got ${parsed.orders}")
            assertEquals(hash, expected.type, order.orderType)
            if (expected.type == OrderType.SHOP_FOR_ITEMS) {
                assertEquals("$hash: items, not units", expected.items, order.itemCount)
                assertFalse(hash, order.isItemCountEstimated)
                assertEquals(hash, CountUnit.ITEMS, order.countUnit)
                assertEquals(hash, expected.items, parsed.itemCount)
                assertTrue(hash, parsed.isShop)
            } else {
                assertTrue("$hash: a deliver-only row reads no count", order.isItemCountEstimated)
                assertEquals("$hash: deliver-only has no shop items", 0, parsed.itemCount)
                assertFalse(hash, parsed.isShop)
            }
            assertNull("$hash: the card shows no time", parsed.timeToCompleteMinutes)
            assertNull(hash, parsed.dueByTimeText)
            assertNull(hash, parsed.dueByTimeMillis)
            assertNull("$hash: no presentation identity, a hash change replaces", parsed.presentationKey)
            assertNull(hash, parsed.assignmentIdHash)
        }
    }

    @Test
    fun `the Extra Earnings badge never changes pay or the hash`() {
        BATCH_FRAMES.forEach { hash ->
            val node = batch(hash)
            assertTrue("precondition: $hash carries the badge", node.findAll { it.text?.startsWith("Extra Earnings") == true }.isNotEmpty())
            val raised = node.rewrite { if (it.text?.startsWith("Extra Earnings") == true) it.copy(text = "Extra Earnings: +\$15") else it }
            assertEquals(hash, offer(node).payAmount!!, offer(raised).payAmount!!, 0.0)
            assertEquals(hash, offer(node).offerHash, offer(raised).offerHash)
        }
    }

    @Test
    fun `a visit's first frame and its settled frame are one offer`() {
        for ((first, settled) in VISITS) {
            assertEquals("$first / $settled", offer(batch(first)).offerHash, offer(batch(settled)).offerHash)
        }
    }

    @Test
    fun `a change in total, type or size changes the hash, the marker's address does not`() {
        val node = batch(BATCH2_SETTLED)
        val base = offer(node).offerHash
        fun text(from: String, to: String) = node.rewrite { if (it.text == from) it.copy(text = to) else it }
        assertNotEquals("total", base, offer(text("\$22.37", "\$23.37")).offerHash)
        assertNotEquals("miles", base, offer(text("13.7 mi", "13.8 mi")).offerHash)
        assertNotEquals("type", base, offer(text("1 Shop & deliver", "1 Deliver only")).offerHash)
        assertNotEquals("size", base, offer(text("7 items (13 units)", "8 items (13 units)")).offerHash)
        val moved = node.rewrite { if (it.contentDescription?.endsWith("Sample St") == true) it.copy(contentDescription = "900 Sample St") else it }
        assertTrue("precondition: the marker desc moved", moved.findAll { it.contentDescription == "900 Sample St" }.isNotEmpty())
        assertEquals("the marker's address is not part of the offer", base, offer(moved).offerHash)
        val hashes = BATCH_FRAMES.map { offer(batch(it)).offerHash }.toSet()
        assertEquals("five batches, five offers", 5, hashes.size)
    }

    @Test
    fun `a whole-dollar total reads as that many dollars and hashes like the same total with cents`() {
        // #1732: the sheet drew the total as "$15". The cents-only pattern read no pay, the card and voice said "Pay
        // unknown", and the hash was built around a null.
        val node = batch(WHOLE_DOLLAR)
        assertEquals(BATCH_ID, match(node)?.ruleId)
        val whole = offer(node)
        assertEquals(15.0, whole.payAmount!!, 0.0)
        assertNotNull(whole.offerHash)
        fun text(to: String) = node.rewrite { if (it.text == "\$15") it.copy(text = to) else it }
        assertEquals("\$15 and \$15.00 are one total", whole.offerHash, offer(text("\$15.00")).offerHash)
        assertNotEquals("\$15 and \$16 are two", whole.offerHash, offer(text("\$16")).offerHash)
        assertNotEquals("\$15 and \$15.01 are two", whole.offerHash, offer(text("\$15.01")).offerHash)
    }

    @Test
    fun `the earnings and tip line never becomes pay, with or without cents in the total`() {
        // "$11.23 batch earnings + $3.77 tip" sits under the total; the pattern is anchored to the whole node, so with the
        // total gone pay is null rather than a figure lifted from that line.
        val node = batch(WHOLE_DOLLAR)
        assertTrue("precondition: the split line is on the frame",
            node.findAll { it.text?.contains("batch earnings") == true }.isNotEmpty())
        val noTotal = node.rewrite { if (it.text == "\$15") it.copy(text = "Total") else it }
        assertNull(offer(noTotal).payAmount)
    }

    @Test
    fun `every batch evaluates from the evaluator's own minutes`() {
        val evaluator = OfferEvaluator()
        val config = EvaluationConfig().forPlatform(Platform.Instacart)
        for ((hash, expected) in EXPECTED) {
            val evaluation = evaluator.evaluate(offer(batch(hash)), config)
            assertTrue("$hash: distance metrics", evaluation.hasDistanceMetrics)
            assertTrue("$hash: estimated minutes ${evaluation.estimatedTimeMinutes}", evaluation.estimatedTimeMinutes > 0.0)
            assertNotEquals("$hash: dollars per mile", 0.0, evaluation.dollarsPerMile, 0.0)
            assertNotEquals("$hash: dollars per hour", 0.0, evaluation.dollarsPerHour, 0.0)
            assertEquals(hash, expected.pay, evaluation.payAmount, 0.0)
            if (expected.type == OrderType.PICKUP) {
                assertEquals("$hash: deliver-only takes the base pickup handling, no shopping",
                    evaluation.pricedBasePickupMinutes!!, evaluation.handlingMinutes!!, 1e-9)
            }
        }
    }

    private fun leg(node: UiNode) = (observe(node).parsed as ParsedFields.OfferFields).pickupLeg

    @Test
    fun `the batch declares a delivery-leg basis and reads the store's address from the titled pin (#1729)`() {
        val expected = mapOf(
            BATCH1_SETTLED to "300 Sample St", BATCH2_SETTLED to "700 Sample St", BATCH3 to "600 Sample St",
            BATCH4 to "1000 Sample St", BATCH5_SETTLED to "700 Sample St",
        )
        for ((hash, address) in expected) {
            assertEquals(hash, address, leg(batch(hash))?.address?.value)
        }
        for (hash in listOf(BATCH1_FIRST, BATCH2_FIRST, BATCH5_FIRST)) {
            val first = leg(batch(hash))
            assertNotNull("$hash: a delivery-leg offer has a leg before its pin draws", first)
            assertNull("$hash: the first frame draws no address", first?.address)
        }
        assertNull("a masked description is not an address", leg(batch(WHOLE_DOLLAR))?.address)
        assertNotNull(leg(batch(WHOLE_DOLLAR)))
    }

    @Test
    fun `two titled pins send nothing, and the address never moves the hash (#1729)`() {
        val node = batch(BATCH2_SETTLED)
        val second = node.rewrite { n ->
            if (n.contentDescription == "Map Marker") n.copy(contentDescription = "900 Sample St") else n
        }
        assertTrue("precondition: two titled pins", second.findAll { it.contentDescription?.endsWith("Sample St") == true }.size == 2)
        val ambiguous = leg(second)
        assertNull(ambiguous?.address)
        assertTrue(ambiguous!!.ambiguous)
        assertEquals(offer(node).offerHash, offer(second).offerHash)
    }

    @Test
    fun `the address is read only inside the map, and a frame without the map reads none (#1729)`() {
        val node = batch(BATCH2_SETTLED)
        // An address-shaped pin outside the map, and none inside it: nothing is read.
        val noPinInMap = node.rewrite { n ->
            if (n.contentDescription?.endsWith("Sample St") == true) n.copy(contentDescription = "Map Marker") else n
        }
        val decoy = noPinInMap.copy(
            children = listOf(UiNode(className = "android.view.View", isClickable = true, contentDescription = "900 Sample St")) +
                noPinInMap.children,
        ).restoreParents()
        assertEquals(BATCH_ID, match(decoy)?.ruleId)
        assertNull("a pin outside the map is never the store", leg(decoy)?.address)

        // No map at all, the decoy still on screen: the optional bind is absent, so the address is dropped.
        val noMap = decoy.rewrite { n ->
            if (n.viewIdResourceName?.endsWith("lfw_map") == true) n.copy(viewIdResourceName = null) else n
        }
        assertTrue("precondition: no map", noMap.findAll { it.viewIdResourceName?.endsWith("lfw_map") == true }.isEmpty())
        assertEquals("the offer is still recognized", BATCH_ID, match(noMap)?.ruleId)
        assertNotNull(leg(noMap))
        assertNull("no scope, no address", leg(noMap)?.address)
        assertEquals(offer(node).offerHash, offer(noMap).offerHash)

        // The real pin, back inside the map, beside the decoy: only the map's is read.
        val withDecoy = node.copy(
            children = listOf(UiNode(className = "android.view.View", isClickable = true, contentDescription = "900 Sample St")) +
                node.children,
        ).restoreParents()
        assertEquals("700 Sample St", leg(withDecoy)?.address?.value)
    }

    @Test
    fun `no other platform's offer carries a store leg (#1729)`() {
        var offers = 0
        val base = File("src/test/resources/snapshots")
        val dirs = base.listFiles { f -> f.isDirectory && f.name !in setOf("INBOX", "UNKNOWN", "SENSITIVE") }.orEmpty()
        for (dir in dirs) {
            for ((name, node, _) in TestResourceLoader.loadSnapshots("snapshots/${dir.name}")) {
                val result = TestRulesetFactory.screenRuleset.matchFirst(node) ?: continue
                if (result.shape != "offer" || result.ruleId.startsWith("instacart.")) continue
                val fields = ParsedFieldsFactory.create(result.shape, result.fields) as? ParsedFields.OfferFields ?: continue
                offers++
                assertNull("${dir.name}/$name (${result.ruleId})", fields.pickupLeg)
            }
        }
        assertTrue("vacuity: DoorDash and Uber offers were checked ($offers)", offers >= 10)
    }

    @Test
    fun `the redact masks every description and keeps the money text`() {
        val rule = TestRulesetFactory.screenRuleset.ruleById(BATCH_ID)!!
        assertFalse("the batch rule declares a redact", rule.redact.isEmpty())
        val node = batch(BATCH2_SETTLED)
        assertTrue("precondition: the marker desc names the store's street",
            node.findAll { it.contentDescription?.endsWith("Sample St") == true }.isNotEmpty())
        val redacted = rule.redact.apply(node)
        val descs = redacted.findAll { it.contentDescription != null }.map { it.contentDescription!! }
        assertTrue("vacuity: the frame carries descriptions", descs.size >= 3)
        descs.forEach { assertTrue("unmasked description: $it", it.startsWith("[redacted")) }
        val texts = redacted.findAll { it.text != null }.map { it.text!! }
        for (kept in listOf("\$22.37", "13.7 mi", "1 Shop & deliver", "7 items (13 units)", "Accept")) {
            assertTrue("$kept must stay readable", kept in texts)
        }
    }

    @Test
    fun `the payment card page and the payout ledger are blocked by view id`() {
        val card = page(
            "payment_cards_page_topBar",
            "Payment card", "Physical card (...0000)", "Digital card (...0000)", "Added to Google Pay",
            "Activate new card", "Report lost or stolen", "Order new card",
        )
        val ledger = page("transaction_history_nav", "Transaction History", "Paid", "Nov 1", "Shopper Rewards Card", "\$0.00")
        val ledgerList = page("transaction_history_recyclerView", "Paid", "Nov 1", "\$0.00")
        for ((name, node, intent) in listOf(
            Triple("card", card, "sensitive.card_details"),
            Triple("ledger", ledger, "sensitive.statements"),
            Triple("ledger list", ledgerList, "sensitive.statements"),
        )) {
            val result = match(node)
            assertEquals(name, SENSITIVE_ID, result?.ruleId)
            assertEquals(name, intent, result?.intent)
            assertTrue("$name: only SensitiveFields is dropped before capture", observe(node).parsed is ParsedFields.SensitiveFields)
        }
    }

    @Test
    fun `the Account menu, the physical-card promo and the selfie-check container stay unblocked`() {
        val frames = listOf(NEGATIVE to ACCOUNT_MENU) + ONLINE_FRAMES.map { ONLINE to it } + BATCH_FRAMES.map { BATCH to it }
        var promo = 0
        var selfie = 0
        frames.forEach { (folder, hash) ->
            val node = snapshot(folder, hash)
            if (node.findAll { it.text?.contains("activate your physical card") == true }.isNotEmpty()) promo++
            if (node.findAll { it.viewIdResourceName?.endsWith("selfie_check_view") == true }.isNotEmpty()) selfie++
            val ruleId = match(node)?.ruleId
            assertFalse("$folder/$hash was blocked as sensitive ($ruleId)", ruleId?.contains("sensitive") == true)
        }
        assertTrue("vacuity: the promo must be on the checked frames ($promo)", promo >= 5)
        assertTrue("vacuity: the selfie-check container must be on the checked frames ($selfie)", selfie >= 8)
    }

    private fun page(id: String, vararg texts: String) = UiNode(
        className = "android.widget.FrameLayout",
        children = listOf(UiNode(className = "android.view.ViewGroup", viewIdResourceName = "$ID_PREFIX/$id")) +
            texts.map { UiNode(className = TEXT_VIEW, text = it) },
    ).restoreParents()

    private fun UiNode.findAll(predicate: (UiNode) -> Boolean): List<UiNode> =
        (if (predicate(this)) listOf(this) else emptyList()) + children.flatMap { it.findAll(predicate) }

    private fun UiNode.rewrite(transform: (UiNode) -> UiNode): UiNode =
        rewriteTree(transform).restoreParents()

    private fun UiNode.rewriteTree(transform: (UiNode) -> UiNode): UiNode =
        transform(copy(children = children.map { it.rewriteTree(transform) }))

    private data class Expected(val pay: Double, val miles: Double, val type: OrderType, val items: Int = 0)

    private companion object {
        const val WIRE = "instacart"
        val PACKAGE = requireNotNull(Platform.Instacart.packageName)
        const val ID_PREFIX = "com.instacart.shopper:id"
        const val TEXT_VIEW = "android.widget.TextView"
        const val BATCH = "batch_offer"
        const val ONLINE = "online"
        const val OFFLINE = "offline"
        const val NEGATIVE = "UNKNOWN/negative"

        const val BATCH_ID = "instacart.screen.batch_offer"
        const val SENSITIVE_ID = "instacart.screen.sensitive.known"

        const val BATCH1_FIRST = "108b17"
        const val BATCH1_SETTLED = "e9fe03"
        const val BATCH2_FIRST = "1a0b83"
        const val BATCH2_SETTLED = "f49cfd"
        const val BATCH3 = "53df40"
        const val BATCH4 = "ae6580"
        const val BATCH5_FIRST = "ecf93d"
        const val BATCH5_SETTLED = "1d06bd"
        const val WHOLE_DOLLAR = "5381ba"
        const val ACCOUNT_MENU = "03af8e"

        val BATCH_FRAMES = listOf(BATCH1_FIRST, BATCH1_SETTLED, BATCH2_FIRST, BATCH2_SETTLED, BATCH3, BATCH4, BATCH5_FIRST, BATCH5_SETTLED)
        val VISITS = listOf(BATCH1_FIRST to BATCH1_SETTLED, BATCH2_FIRST to BATCH2_SETTLED, BATCH5_FIRST to BATCH5_SETTLED)

        val EXPECTED = mapOf(
            BATCH1_FIRST to Expected(12.05, 3.4, OrderType.SHOP_FOR_ITEMS, items = 2),
            BATCH1_SETTLED to Expected(12.05, 3.4, OrderType.SHOP_FOR_ITEMS, items = 2),
            BATCH2_FIRST to Expected(22.37, 13.7, OrderType.SHOP_FOR_ITEMS, items = 7),
            BATCH2_SETTLED to Expected(22.37, 13.7, OrderType.SHOP_FOR_ITEMS, items = 7),
            BATCH3 to Expected(12.05, 2.6, OrderType.SHOP_FOR_ITEMS, items = 1),
            BATCH4 to Expected(14.10, 1.9, OrderType.SHOP_FOR_ITEMS, items = 3),
            BATCH5_FIRST to Expected(18.73, 13.9, OrderType.PICKUP),
            BATCH5_SETTLED to Expected(18.73, 13.9, OrderType.PICKUP),
            WHOLE_DOLLAR to Expected(15.0, 16.8, OrderType.SHOP_FOR_ITEMS, items = 2),
        )

        val ONLINE_FRAMES = listOf("f09216", "3e1dd9", "06ea19", "70174b", "0c64a6", "e9281c", "d3280f", "5ec89b", "fc63ec", "e508d7")
        val OFFLINE_FRAMES = listOf("c34557", "55cfad", "318ea6", "de8f66", "158173", "7b82fd", "acac52")
        val NEGATIVE_FRAMES = listOf("29b1c4", "16cad9", "98b4f8", "5d91e8", ACCOUNT_MENU, "8ebf58", "f7d036", "317474", "27c63f")
    }
}
