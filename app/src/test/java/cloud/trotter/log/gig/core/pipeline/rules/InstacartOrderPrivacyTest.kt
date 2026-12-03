package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.PlatformAppVersions
import cloud.trotter.log.gig.core.pipeline.SensitiveTextMarkers
import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.capture.schema.UiNodeSchema
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File
import java.util.Locale

/**
 * #1730 — an accepted Instacart batch's order screens (`matchers/rules-unbound/instacart.json5`, debug build only),
 * pinned against the fielded frames of one order (Instacart 4.507.5-p), every customer value replaced by a stand-in.
 *
 * - The checkout's payment step, the receipt camera, its review (the OCR read of the receipt's date and total) and
 *   the receipt barcode scanner are blocked by `instacart.screen.sensitive.known`: they classify sensitive, which the
 *   content gate drops before any capture. With no rule loaded, the text-bearing ones still trip the
 *   `SensitiveTextMarkers` backstop, which drops an UNKNOWN capture.
 * - Seven order surfaces are recognized by rules with no `state` and no parse, and each rule's redact masks every
 *   string on the frame except its own anchor labels. The keep is per field (`keepExact`): any other field on an
 *   anchor node masks, and a chat message that reads like a picker label masks. The envelope the real
 *   [CaptureWriter] writes carries no stand-in customer value, and it still classifies to the same rule.
 * - The checkout's sparse first frame is not blocked (no anchor separates it); it is the documented residual.
 */
class InstacartOrderPrivacyTest {

    private val ruleset = TestRulesetFactory.screenRuleset

    private val classifier = ObservationClassifier(
        mock<JsonRuleInterpreter> { on { generation } doReturn RuleGeneration(screens = TestRulesetFactory.screenRuleset) },
        mock<ReplayMetadataProvider> { on { current() } doReturn ReplayMetadata.EMPTY },
        PlatformAppVersions.NONE,
    )

    private val redaction = object : ScreenRedactionSource {
        override fun redactFor(ruleId: String): CompiledRedact? = ruleset.ruleById(ruleId)?.redact
    }

    private class RecordingBus : CaptureBus {
        val envelopes = mutableListOf<String>()
        override fun offer(
            captureId: String,
            source: String,
            classification: String?,
            platform: String,
            envelopeJson: String,
            contentHash: Int?,
        ): String? {
            envelopes += envelopeJson
            return captureId
        }
    }

    private fun snapshot(folder: String, hash: String): UiNode {
        val dir = File("src/test/resources/snapshots/$folder")
        val name = dir.list().orEmpty().singleOrNull { it.endsWith("__$hash.json") }
            ?: error("fixture $folder/*__$hash.json is missing; this test's subject moved or was pruned")
        return TestResourceLoader.loadNode(File(dir, name))
    }

    private fun match(node: UiNode) = ruleset.matchFirst(node, platformWire = WIRE)

    private fun event(tree: UiNode) = PipelineEvent.Screen(
        timestamp = 1_000L,
        tree = tree,
        snapshot = TreeSnapshot(tree, packageName = PACKAGE),
        packageName = PACKAGE,
    )

    private fun observe(tree: UiNode): Observation.Screen = classifier.classify(event(tree))

    /** The envelope the real [CaptureWriter] offers for [tree], classified by the real classifier. */
    private fun envelope(tree: UiNode, obs: Observation.Screen = observe(tree)): String? {
        val bus = RecordingBus()
        CaptureWriter(bus, PipelineStats()).captureScreen(obs, event(tree), redaction)
        return bus.envelopes.singleOrNull()
    }

    private fun payloadOf(envelope: String): UiNode =
        TestResourceLoader.nodeFromElement(Json.parseToJsonElement(envelope).jsonObject.getValue("payload"))

    private fun UiNode.walk(): List<UiNode> = listOf(this) + children.flatMap { it.walk() }

    /** A copy of this tree with [transform] applied to every node (children rewritten after their parent). */
    private fun UiNode.rewrite(transform: (UiNode) -> UiNode): UiNode {
        fun go(n: UiNode): UiNode = transform(n).copy(children = n.children.map { go(it) })
        return go(this).restoreParents()
    }

    private fun UiNode.strings(): List<String> =
        walk().flatMap { node -> node.scrubbableStrings().mapNotNull { it.second } }

    @Test
    fun `each order frame is its own surface rule, with no flow, mode, target or effect`() {
        for (f in ORDER_FRAMES) {
            val result = match(snapshot(f.folder, f.hash)) ?: throw AssertionError("${f.hash} classified UNKNOWN")
            assertEquals(f.hash, f.ruleId, result.ruleId)
            assertEquals("${f.hash}: the folder is the intent", f.folder, result.intent)
            assertNull(f.hash, result.flow)
            assertNull(f.hash, result.modeHint)
            assertTrue(f.hash, result.targets.isEmpty())
            assertTrue(f.hash, result.effects.isEmpty())
            assertEquals("${f.hash}: no parse", ParsedFields.None, observe(snapshot(f.folder, f.hash)).parsed)
        }
        assertEquals("one fixture per surface at least", ORDER_RULES.toSet(), ORDER_FRAMES.map { it.ruleId }.toSet())
    }

    @Test
    fun `the written envelope carries no customer value, keeps only anchors, and still classifies`() {
        for (f in ORDER_FRAMES) {
            val tree = snapshot(f.folder, f.hash)
            val source = UiNodeSchema.serialize(tree)
            for (s in f.teeth) assertTrue("${f.hash}: teeth, the fixture must carry '$s'", source.contains(s))

            val json = envelope(tree) ?: throw AssertionError("${f.hash}: a recognized order frame is still captured")
            for (s in STAND_INS) assertFalse("${f.hash}: a stand-in customer value persisted", json.contains(s))

            val payload = payloadOf(json)
            val anchors = ANCHORS.getValue(f.ruleId)
            payload.strings().forEach { value ->
                assertTrue(
                    "${f.hash}: '$value' is neither masked nor one of the rule's anchors",
                    value.contains("[redacted") || value in anchors,
                )
            }
            assertEquals("${f.hash}: the masked envelope must still recognize", f.ruleId, match(payload)?.ruleId)
        }
    }

    /**
     * Sol round 1 S1: an anchor exemption kept the whole node, so a customer value in another field of an anchor node
     * (`desc = "Batch details"`, `state = "Alex"`) shipped raw. Every scrubbable field an anchor node leaves empty is
     * filled with a stand-in: once all of them, once all but text and description.
     */
    @Test
    fun `a customer value in any other field of an anchor node masks, and the anchor stays`() {
        val fillers: List<Pair<String, (UiNode) -> UiNode>> = listOf(
            "every empty field" to { n -> n.mapScrubbableStrings { it ?: STAND_IN } },
            "every empty field but text and desc" to { n ->
                n.mapScrubbableStrings { it ?: STAND_IN }.copy(text = n.text, contentDescription = n.contentDescription)
            },
        )
        for (f in ORDER_FRAMES) {
            val anchors = ANCHORS.getValue(f.ruleId)
            val prefixes = KEPT_PREFIXES[f.ruleId].orEmpty()
            fun isAnchorNode(n: UiNode) = n.scrubbableStrings().any { (_, v) ->
                v != null && (anchors.any { it.equals(v, ignoreCase = true) } || prefixes.any { v.startsWith(it) })
            }
            for ((label, fill) in fillers) {
                var filled = 0
                val tree = snapshot(f.folder, f.hash).rewrite { n -> if (isAnchorNode(n)) fill(n).also { filled++ } else n }
                assertTrue("${f.hash} ($label): vacuity, no anchor node filled", filled > 0)
                assertTrue(
                    "${f.hash} ($label): the stand-in is on the frame",
                    UiNodeSchema.serialize(tree).contains(STAND_IN),
                )

                val json = envelope(tree) ?: throw AssertionError("${f.hash} ($label): no envelope")
                for (s in STAND_INS + STAND_IN) assertFalse("${f.hash} ($label): '$s' persisted", json.contains(s))
                val payload = payloadOf(json)
                payload.strings().forEach { value ->
                    assertTrue(
                        "${f.hash} ($label): '$value' is neither masked nor one of the rule's anchors",
                        value.contains("[redacted") || value in anchors,
                    )
                }
                assertEquals("${f.hash} ($label): the masked envelope must still recognize", f.ruleId, match(payload)?.ruleId)
            }
        }
    }

    /**
     * Sol round 1 S2: the picker labels are kept by structure (a TextView that is not screen-reader focusable, the
     * label merged into its clickable row), not by text, so a chat message or system line that reads exactly like a
     * picker label still masks.
     */
    @Test
    fun `a chat message that reads like a picker label masks`() {
        val replaced = mutableSetOf<Int>()
        val original = snapshot("order_chat_thread", "d5101a")
        val nodes = original.walk()
        val tree = original.rewrite { n ->
            val replacement = when {
                n.text == CHAT_LINE -> "Take photo"
                n.text?.startsWith("We let Alex know") == true -> "Pick From Gallery"
                else -> null
            }
            if (replacement == null) n else n.copy(text = replacement).also { replaced += nodes.indexOfFirst { it === n } }
        }
        assertEquals("both lines found", 2, replaced.size)

        val payload = payloadOf(envelope(tree) ?: throw AssertionError("d5101a: no envelope"))
        assertEquals("the masked envelope must still recognize", "instacart.screen.order_chat_thread", match(payload)?.ruleId)
        val out = payload.walk()
        assertEquals("the envelope keeps the tree's shape", nodes.size, out.size)
        for (i in replaced) {
            assertTrue("message node $i: focusable text", nodes[i].isScreenReaderFocusable)
            assertEquals("message node $i must mask", CompiledRedact.REDACTED, out[i].text)
        }
        for (label in listOf("Take photo", "Pick From Gallery")) {
            assertEquals("the picker row '$label' still keeps its label", 1, out.count { it.text == label })
        }
    }

    @Test
    fun `a tap on a Messages row inherits the list's mask`() {
        val tree = snapshot(CHAT_LIST, "bfb51b")
        val row = tree.walk().single { it.isClickable && it.walk().any { n -> n.text == "Alex B" } }
        val bus = RecordingBus()
        CaptureWriter(bus, PipelineStats()).captureClick(
            Observation.Click(
                timestamp = 1_000L, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
            ),
            PipelineEvent.Click(timestamp = 1_000L, node = row, packageName = PACKAGE),
            screenTarget = CHAT_LIST,
            screenRuleId = "instacart.screen.$CHAT_LIST",
            screenRedaction = redaction,
        )
        val json = bus.envelopes.single()
        assertFalse("the tapped row's customer name persisted", json.contains("Alex"))
    }

    @Test
    fun `the checkout and receipt frames are blocked by the priority-0 sensitive rule`() {
        for ((hash, intent) in BLOCKED) {
            val node = snapshot(SENSITIVE, hash)
            val result = match(node)
            assertEquals(hash, SENSITIVE_ID, result?.ruleId)
            assertEquals(hash, intent, result?.intent)
            assertTrue("$hash: only SensitiveFields is dropped by the content gate", observe(node).parsed is ParsedFields.SensitiveFields)
        }
        val rule = ruleset.ruleById(SENSITIVE_ID)!!
        assertEquals(0, rule.priority)
        assertFalse("sensitive.known is non-overrideable", rule.overrideable)
    }

    @Test
    fun `invented totals, dates and digits change nothing`() {
        val checkout = page("Items", "View all", "1. Select payment", "Credit", "\$57.12", "Done")
        val review = page("Right receipt edge", "Left receipt edge", "December 1, 2026", "\$63.18", "Take photo", "Confirm photos")
        val camera = page("Confirm payment details by taking up to 6 photos of the receipt.", "Take photo")
        for ((name, node, intent) in listOf(
            Triple("checkout", checkout, "sensitive.checkout_payment"),
            Triple("receipt review", review, "sensitive.receipt_capture"),
            Triple("receipt camera", camera, "sensitive.receipt_capture"),
        )) {
            assertEquals(name, SENSITIVE_ID, match(node)?.ruleId)
            assertEquals(name, intent, match(node)?.intent)
            assertTrue(name, observe(node).parsed is ParsedFields.SensitiveFields)
        }
        for (id in SCANNER_IDS) {
            val scanner = UiNode(
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNode(className = "android.view.ViewGroup", viewIdResourceName = "com.instacart.shopper:id/$id"),
                    UiNode(className = TEXT_VIEW, text = "0000 1111 2222"),
                ),
            ).restoreParents()
            assertEquals(id, SENSITIVE_ID, match(scanner)?.ruleId)
            assertEquals(id, "sensitive.receipt_scan", match(scanner)?.intent)
        }
    }

    @Test
    fun `with no rule loaded, the backstop drops every text-bearing block frame`() {
        for (keyword in NEW_KEYWORDS) {
            assertEquals(keyword, keyword, SensitiveTextMarkers.findMarker(keyword))
        }
        for (hash in TEXT_BEARING_BLOCKS) {
            val node = snapshot(SENSITIVE, hash)
            assertNotNull("$hash: no marker hit", SensitiveTextMarkers.findMarker(node))
            val unknown = Observation.Screen(
                timestamp = 1_000L, captureId = null, ruleId = null, metadata = ReplayMetadata.EMPTY,
                flow = null, modeHint = null, parsed = ParsedFields.None, target = UNKNOWN_TARGET,
            )
            assertNull("$hash: an UNKNOWN capture of it is dropped", envelope(node, unknown))
        }
    }

    /**
     * The residual: the checkout's first frame, drawing in, shows only Close / Chat / More Options and Done. Nothing
     * Instacart-specific separates it from other order pages, so no rule blocks it and it stays UNKNOWN. If a
     * structural anchor is added for it, this test and its `UNKNOWN/negative/` placement move with that change.
     */
    @Test
    fun `the checkout's sparse first frame is a known residual, not blocked`() {
        val node = snapshot(NEGATIVE, RESIDUAL)
        assertNull("the sparse checkout frame is not claimed by any rule", match(node))
        assertNull("nor by the marker backstop", SensitiveTextMarkers.findMarker(node))
        assertTrue("the fielded frame carries no payment value", node.strings().none { it.contains('$') })
    }

    @Test
    fun `no order rule claims a committed frame outside its own folder`() {
        val base = File("src/test/resources/snapshots")
        val folders = base.listFiles { f -> f.isDirectory && f.name !in setOf("INBOX", "UNKNOWN") }
            ?.map { it.name }.orEmpty() + NEGATIVE
        var scanned = 0
        for (folder in folders) {
            for ((filename, node, _) in TestResourceLoader.loadSnapshots("snapshots/$folder")) {
                scanned++
                val ruleId = match(node)?.ruleId ?: continue
                if (ruleId in ORDER_RULES) {
                    assertEquals("$folder/$filename claimed by $ruleId", "instacart.screen.$folder", ruleId)
                }
            }
        }
        assertTrue("vacuity: scanned $scanned frames", scanned > 500)
    }

    @Test
    fun `the new keywords appear on no committed non-sensitive frame`() {
        val base = File("src/test/resources/snapshots")
        val folders = base.listFiles { f -> f.isDirectory && f.name !in setOf("INBOX", "UNKNOWN", SENSITIVE) }
            ?.map { it.name }.orEmpty() + NEGATIVE
        var scanned = 0
        for (folder in folders) {
            for ((filename, node, _) in TestResourceLoader.loadSnapshots("snapshots/$folder")) {
                scanned++
                val text = node.allScrubbableText().joinToString(" ").lowercase(Locale.ROOT)
                for (keyword in NEW_KEYWORDS) {
                    assertFalse("$folder/$filename carries '$keyword'", text.contains(keyword.lowercase(Locale.ROOT)))
                }
            }
        }
        assertTrue("vacuity: scanned $scanned frames", scanned > 500)
    }

    private fun page(vararg texts: String) = UiNode(
        className = "android.widget.FrameLayout",
        children = texts.map { UiNode(className = TEXT_VIEW, text = it) },
    ).restoreParents()

    private data class Frame(val folder: String, val hash: String, val teeth: List<String>) {
        val ruleId: String get() = "instacart.screen.$folder"
    }

    private companion object {
        const val WIRE = "instacart"
        val PACKAGE = requireNotNull(Platform.Instacart.packageName)
        const val TEXT_VIEW = "android.widget.TextView"
        const val SENSITIVE = "SENSITIVE"
        const val NEGATIVE = "UNKNOWN/negative"
        const val SENSITIVE_ID = "instacart.screen.sensitive.known"
        const val CHAT_LIST = "order_chat_list"
        const val RESIDUAL = "c1778e"

        const val CHAT_LINE = "Hi! The store is out of one item. I picked a close match."

        val ORDER_FRAMES = listOf(
            Frame("order_delivery", "2e64e9", listOf("Message Alex", "Call Alex", "100 Sample Drive", "Sample City TX 78000")),
            Frame("order_delivery_intro", "afd95e", listOf("Alex B.")),
            Frame("order_gather_bags", "50b94e", listOf("Gather Alex B's bags")),
            Frame("order_head_to_store", "6e12df", listOf("Alex B. (12th order)", "100 SAMPLE ROAD, SAMPLE CITY")),
            Frame(CHAT_LIST, "bfb51b", listOf("Alex B")),
            Frame("order_chat_thread", "2a8993", listOf("\"Alex\"")),
            Frame("order_chat_thread", "d5101a", listOf("\"Alex\"", CHAT_LINE, "We let Alex know")),
            Frame("order_chat_thread", "963475", listOf("\"Alex\"", CHAT_LINE, "Alex was notified")),
            Frame("order_chat_camera", "06c468", emptyList()),
        )

        val ORDER_RULES = listOf(
            "order_delivery", "order_delivery_intro", "order_gather_bags", "order_head_to_store",
            CHAT_LIST, "order_chat_thread", "order_chat_camera",
        ).map { "instacart.screen.$it" }

        /** The fixtures' stand-ins for the customer and the dasher's chat (the intake MANIFEST's replacement map). */
        val STAND_INS = listOf(
            "Alex", "100 Sample Drive", "Sample City TX 78000", "12th order", "100 SAMPLE ROAD",
            "Hi! The store is out of one item", "Let me know if that works for you", "Going ahead with these",
        )

        /** A stand-in customer value written into the empty fields of an anchor node. */
        const val STAND_IN = "Alex Companion"

        /** The prefixes a rule keeps through `keepPrefix` (the rest of the field masks). */
        val KEPT_PREFIXES = mapOf(
            "instacart.screen.order_gather_bags" to listOf("Gather ", "Check for these items"),
        )

        /** Each rule's own anchor labels: the only strings its redact keeps whole. */
        val ANCHORS = mapOf(
            "instacart.screen.order_delivery" to setOf("Delivery steps", "Confirm arrival", "Navigate"),
            "instacart.screen.order_delivery_intro" to setOf("Delivery", "Start delivery"),
            "instacart.screen.order_gather_bags" to setOf("Next"),
            "instacart.screen.order_head_to_store" to setOf("Head to this store", "Batch summary", "Start shopping"),
            "instacart.screen.order_chat_list" to setOf("Current Customers", "Messages"),
            "instacart.screen.order_chat_thread" to setOf("Batch details", "Add photo", "Send", "Take photo", "Pick From Gallery"),
            "instacart.screen.order_chat_camera" to setOf("Send"),
        )

        val BLOCKED = listOf(
            "7ecdf6" to "sensitive.checkout_payment",
            "e8c874" to "sensitive.receipt_capture",
            "4396e0" to "sensitive.receipt_capture",
            "4381c7" to "sensitive.receipt_scan",
        )
        val TEXT_BEARING_BLOCKS = listOf("7ecdf6", "e8c874", "4396e0")
        val SCANNER_IDS = listOf(
            "is_receiptScan_topNav", "is_receiptScan_header", "is_receiptScan_barcodeLayout", "is_receiptScan_footerButton",
        )
        val NEW_KEYWORDS = listOf(
            "1. Select payment", "Confirm payment details by taking up to", "Right receipt edge", "Left receipt edge",
        )
    }
}
