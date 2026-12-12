package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.domain.capture.schema.UiNodeSchema
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #624 (VET V2) corpus-validate for the recognized-frame customer-marker backstop.
 *
 * It mirrors the production capture flow — recognize the frame, apply that rule's
 * `redact`, THEN run [CustomerTextMarkers.firstUnredactedMarker] — over EVERY
 * committed, already-redacted snapshot (intent folders AND the nested session
 * replay fixtures under `sessions`, #620 review F6), and asserts ZERO hits. The
 * corpus is clean by construction, so ANY hit is a false positive: this is what
 * pins the marker set (why "Heading to " — a STORE-name prefix on pickup-nav
 * frames — is deliberately excluded, VET V2) and proves the #624 rule/data fixes
 * (dropoff_reminder, pickup_verify_items) leave the corpus scrub-free.
 *
 * This test walks the tree itself (rather than [TestResourceLoader.loadSnapshots],
 * which is non-recursive) so the session frames are covered too; the shared loader
 * stays non-recursive because GoldenSnapshotRegressionTest iterates the session
 * dir as an intent folder and would break if it recursed.
 *
 * SCOPE (#910): this pin covers the TEXT-marker scan on the RECOGNIZED path only —
 * that is the contract, and it is unchanged. The id scan is not asserted ZERO here: the
 * `user_name` id legitimately carries MERCHANT text on recognized pickup frames ("Pickup
 * from <store>", which `pickup_pre_arrival` parses as `storeName`). Since #1320 the id
 * scan runs on recognized envelopes as part of the belt, and its hits on this corpus are
 * an audited list instead (the belt test below).
 */
class CaptureBackstopCorpusTest {

    private val screenRuleset = TestRulesetFactory.screenRuleset

    @Test
    fun `the customer-marker backstop finds zero leaks across the redacted corpus`() {
        val base = File("src/test/resources/snapshots")
        assertTrue("snapshot corpus dir must exist", base.isDirectory)

        var scanned = 0
        base.walkTopDown()
            .filter { it.isFile && it.extension == "json" }
            .filter { it.relativeTo(base).invariantSeparatorsPath.substringBefore('/') !in SKIP }
            .sortedBy { it.path }
            .forEach { file ->
                // Some session envelopes are click/notification captures whose payload
                // isn't a UiNode tree — they decode to an empty node (or throw) and
                // classify UNKNOWN, so they're harmlessly skipped.
                val node = try {
                    TestResourceLoader.loadNode(file)
                } catch (_: Exception) {
                    return@forEach
                }
                // This test validates the RECOGNIZED path only (rule → its redact →
                // backstop scan). UNKNOWN frames are also scrubbed by this backstop now
                // (#806, on the CaptureWriter UNKNOWN screen/notif/click paths), but the
                // committed corpus here is all recognized, redacted fixtures — an
                // unmatched frame has no rule redact to mirror, so it's skipped.
                val match = screenRuleset.matchFirst(node) ?: return@forEach
                // Mirror captureScreen: recognized rule's redact first, then backstop scan.
                val redacted = screenRuleset.ruleById(match.ruleId)
                    ?.redact?.takeUnless { it.isEmpty() }
                    ?.apply(node)
                    ?: node
                // #1116: the gated return-line name scan runs on UNKNOWN envelopes only, but vetting it here
                // proves no recognized fixture's kept text (and no `Return to dash` chrome) would trip it.
                assertFalse(
                    "${file.path} (rule ${match.ruleId}) carries a raw return-line name after its redact",
                    CustomerTextMarkers.hasUnredactedReturnName(redacted),
                )
                val marker = CustomerTextMarkers.firstUnredactedMarker(redacted)
                assertNull(
                    "${file.path} leaked an un-redacted customer marker '$marker' " +
                        "(rule ${match.ruleId}) — a false positive on a clean corpus; fix the rule's " +
                        "redact or the marker set",
                    marker,
                )
                scanned++
            }

        assertTrue("expected a non-empty corpus", scanned > 0)
    }

    /**
     * #1116 — a SEPARATE, recursive UNKNOWN simulation of the address-block backstop
     * ([UnknownAddressBackstop]) over every committed tree: intent folders, the nested session frames
     * and the committed negative UNKNOWN corpus (`UNKNOWN/negative/`). The test above is untouched.
     *
     * Production runs the detector on UNKNOWN frames only, so a hit on a RECOGNIZED fixture is not a
     * production false positive — it would only cost triage text if that frame ever fell UNKNOWN. Hits
     * are therefore audited, not exempted: every node the detector selects is listed in [EXPECTED_HITS]
     * by file and preorder index, and any change in that set fails (a new hit, or a listed one gone).
     *
     * The corpus is already redacted, so it cannot prove recall on its own: each tree also gets a
     * synthetic address block injected beside its content, which must mask while every original node
     * stays byte-identical to the uninjected scrub. Failure messages carry paths and indices, never text.
     */
    @Test
    fun `the address-block backstop hits only the audited nodes and masks an injected block in every tree`() {
        val base = File("src/test/resources/snapshots")
        val hits = sortedSetOf<String>()
        val returnHits = sortedSetOf<String>()
        var returnToDashSeen = 0
        var scanned = 0
        base.walkTopDown()
            .filter { it.isFile && it.extension == "json" }
            .filter { committedForAddressScan(it.relativeTo(base).invariantSeparatorsPath) }
            .sortedBy { it.path }
            .forEach { file ->
                val node = try {
                    TestResourceLoader.loadNode(file)
                } catch (_: Exception) {
                    return@forEach
                }
                val path = file.relativeTo(base).invariantSeparatorsPath
                val selection = UnknownAddressBackstop.select(node)
                if (CustomerTextMarkers.hasUnredactedReturnName(node)) returnHits += path
                if (containsText(node, "Return to dash")) returnToDashSeen++
                var index = 0
                fun walk(n: UiNode) {
                    if (index in selection) hits += "$path#$index"
                    index++
                    n.children.forEach { walk(it) }
                }
                walk(node)

                val injected = node.copy(children = node.children + injectedBlock())
                val scrubbedOriginal = CustomerTextMarkers.scrubUnknown(node, selection)
                val scrubbedInjected = CustomerTextMarkers.scrubUnknown(injected, UnknownAddressBackstop.select(injected))
                val block = UiNodeSchema.serialize(scrubbedInjected.children.last())
                for (secret in INJECTED_SECRETS) {
                    assertFalse("$path: an injected block value survived", block.contains(secret))
                }
                assertTrue("$path: the injected header is chrome", block.contains(INJECTED_HEADER))
                assertEquals(
                    "$path: injecting a block changed an original node",
                    UiNodeSchema.serialize(scrubbedOriginal),
                    UiNodeSchema.serialize(scrubbedInjected.copy(children = scrubbedInjected.children.dropLast(1))),
                )
                scanned++
            }
        assertTrue("expected a non-empty corpus", scanned > 500)
        assertTrue("teeth: the corpus carries the Return to dash chrome", returnToDashSeen > 0)
        assertEquals(
            "the gated return-line scan's committed-tree hits changed (paths only) — audit each",
            EXPECTED_RETURN_HITS.joinToString("\n"),
            returnHits.joinToString("\n"),
        )
        val added = hits - EXPECTED_HITS.toSet()
        val gone = EXPECTED_HITS.toSet() - hits
        assertTrue(
            "address-block selections changed — audit each node (file#preorder index)\n" +
                "new:\n${added.joinToString("\n")}\ngone:\n${gone.joinToString("\n")}",
            added.isEmpty() && gone.isEmpty(),
        )
    }

    /**
     * #1703 — the tapped-name scan ([CustomerTextMarkers.hasTappedName]), which runs on UNKNOWN click envelopes only,
     * over the tapped node of every committed click envelope (sessions included): it finds no name there, and a name
     * injected beside each tapped node masks while every original node stays byte-identical. Failure messages carry
     * paths, never text.
     */
    @Test
    fun `the tapped-name scan finds no name on committed clicks and masks one injected beside each`() {
        val base = File("src/test/resources/snapshots")
        var clicks = 0
        base.walkTopDown()
            .filter { it.isFile && it.extension == "json" }
            .filter { committedForAddressScan(it.relativeTo(base).invariantSeparatorsPath) }
            .sortedBy { it.path }
            .forEach { file ->
                val envelope = try {
                    Json.parseToJsonElement(file.readText()).jsonObject
                } catch (_: Exception) {
                    return@forEach
                }
                if ((envelope["pipelineId"] as? JsonPrimitive)?.content != "accessibility.click") return@forEach
                val path = file.relativeTo(base).invariantSeparatorsPath
                val node = TestResourceLoader.nodeFromElement(envelope.getValue("payload").jsonObject.getValue("node"))
                assertFalse("$path: a committed tapped node reads as a customer name", CustomerTextMarkers.hasTappedName(node))

                val injected = node.copy(children = node.children + UiNode(text = "Injectedfirst Q. #4F7A2"))
                val scrubbed = CustomerTextMarkers.scrubUnknown(injected, UnknownAddressBackstop.select(injected), tappedNode = true)
                assertFalse("$path: the injected name survived", UiNodeSchema.serialize(scrubbed).contains("Injectedfirst"))
                assertEquals(
                    "$path: injecting a name changed an original node",
                    UiNodeSchema.serialize(CustomerTextMarkers.scrubUnknown(node, UnknownAddressBackstop.select(node), tappedNode = true)),
                    UiNodeSchema.serialize(scrubbed.copy(children = scrubbed.children.dropLast(1))),
                )
                clicks++
            }
        assertTrue("expected the committed click envelopes", clicks >= 20)
    }

    /**
     * #1320 — the recognized-frame belt ([CustomerTextMarkers.scrubRecognized]) over every committed tree, by the same
     * walk as the address-block test above (sessions and `UNKNOWN/negative/` included, no folder exempted):
     *  - run on the RAW committed tree (as if a winning rule had masked nothing), every node it changes is listed in
     *    [EXPECTED_BELT_HITS] by file and preorder index, and any change in that set fails;
     *  - on every tree a rule recognizes, the production order (that rule's redact, then the belt) changes only
     *    audited nodes;
     *  - an overlay with every slot the belt owns ([injectedOverlay]) is appended to each recognized tree, put through
     *    the SAME winner's redact and the belt: none of its values survives, and every original node is byte-identical
     *    to the run without it.
     * Failure messages carry paths and indices, never text.
     */
    @Test
    fun `the recognized belt hits only the audited nodes and masks injected overlay slots in every recognized tree`() {
        val base = File("src/test/resources/snapshots")
        val rawHits = sortedSetOf<String>()
        var recognized = 0
        base.walkTopDown()
            .filter { it.isFile && it.extension == "json" }
            .filter { committedForAddressScan(it.relativeTo(base).invariantSeparatorsPath) }
            .sortedBy { it.path }
            .forEach { file ->
                val node = try {
                    TestResourceLoader.loadNode(file)
                } catch (_: Exception) {
                    return@forEach
                }
                val path = file.relativeTo(base).invariantSeparatorsPath
                changedNodes(node, CustomerTextMarkers.scrubRecognized(node, node).tree).forEach { rawHits += "$path#$it" }

                val match = screenRuleset.matchFirst(node) ?: return@forEach
                val redact = screenRuleset.ruleById(match.ruleId)?.redact
                val redacted = redact?.apply(node) ?: node
                val belted = CustomerTextMarkers.scrubRecognized(node, redacted).tree
                val production = changedNodes(redacted, belted).map { "$path#$it" }
                assertTrue(
                    "$path (rule ${match.ruleId}): belt hits after the rule's redact outside the audit: " +
                        (production - EXPECTED_BELT_HITS),
                    EXPECTED_BELT_HITS.containsAll(production),
                )

                val injected = node.copy(children = node.children + injectedOverlay()).restoreParents()
                val injectedBelted = CustomerTextMarkers.scrubRecognized(injected, redact?.apply(injected) ?: injected).tree
                val overlay = UiNodeSchema.serialize(injectedBelted.children.last())
                for (secret in OVERLAY_SECRETS) {
                    assertFalse("$path (rule ${match.ruleId}): an injected overlay value survived", overlay.contains(secret))
                }
                assertEquals(
                    "$path (rule ${match.ruleId}): injecting an overlay changed an original node",
                    UiNodeSchema.serialize(belted),
                    UiNodeSchema.serialize(injectedBelted.copy(children = injectedBelted.children.dropLast(1))),
                )
                recognized++
            }
        assertTrue("expected the recognized corpus", recognized > 300)
        val added = rawHits - EXPECTED_BELT_HITS
        val gone = EXPECTED_BELT_HITS - rawHits
        assertTrue(
            "recognized-belt selections changed — audit each node (file#preorder index)\n" +
                "new:\n${added.joinToString("\n")}\ngone:\n${gone.joinToString("\n")}",
            added.isEmpty() && gone.isEmpty(),
        )
    }

    /** Preorder indices of the nodes whose serialized strings differ between two trees of the same shape. */
    private fun changedNodes(before: UiNode, after: UiNode): List<Int> {
        val out = mutableListOf<Int>()
        var index = 0
        fun walk(b: UiNode, a: UiNode) {
            if (b.scrubbableStrings() != a.scrubbableStrings()) out += index
            index++
            b.children.zip(a.children).forEach { (cb, ca) -> walk(cb, ca) }
        }
        walk(before, after)
        return out
    }

    /** Every slot shape the belt owns, as an overlay would inflate it: attributions, Contact, ids, a composite input, a venue pair. */
    private fun injectedOverlay() = UiNode(
        className = "android.widget.LinearLayout",
        children = listOf(
            UiNode(text = "For Injectedname Q • Injected Bistro"),
            UiNode(
                className = "android.widget.EditText",
                viewIdResourceName = "com.doordash.driverapp:id/message_input",
                children = listOf(UiNode(className = "android.widget.TextView", text = "Injecteddraft wants oat milk")),
            ),
            UiNode(text = "For Injectedfirst by 12:28"),
            UiNode(viewIdResourceName = "com.doordash.driverapp:id/step_title", text = "Contact Injectedname Q"),
            UiNode(viewIdResourceName = "com.doordash.driverapp:id/customer_name", text = "Injectedcustomer R"),
            UiNode(viewIdResourceName = "com.doordash.driverapp:id/tvLastMessage", text = "Injected gate note"),
            UiNode(children = listOf(UiNode(text = "Injected Venue Clinic"), UiNode(text = "Injectedtown,  78111"))),
        ),
    )

    private fun containsText(node: UiNode, prefix: String): Boolean =
        node.text?.startsWith(prefix) == true || node.children.any { containsText(it, prefix) }

    private fun injectedBlock() = UiNode(
        className = "android.view.View",
        children = listOf(
            UiNode(text = INJECTED_HEADER),
            UiNode(children = listOf(UiNode(text = "4321 Injected Hollow Dr"), UiNode(text = "Sampleton, TX 78111"))),
            UiNode(text = "\"Injected note by the side gate\""),
            UiNode(children = listOf(UiNode(text = "8642"))),
            UiNode(children = listOf(UiNode(text = "9753 Injectedlane Dr"), UiNode(text = INJECTED_HEADER))),
            UiNode(contentDescription = "Injectedway St, Injectedtown, TX, USA"),
            UiNode(text = "Injectedoak Rd & Injectedelm Ln, Injectedtown"),
        ),
    )

    private fun committedForAddressScan(relative: String): Boolean {
        val top = relative.substringBefore('/')
        return when (top) {
            "INBOX", "SENSITIVE" -> false
            "UNKNOWN" -> relative.startsWith("UNKNOWN/negative/")
            else -> true
        }
    }

    companion object {
        private const val INJECTED_HEADER = "Injected details"
        private val INJECTED_SECRETS = listOf(
            "Injected Hollow", "78111", "side gate", "8642", "Injectedlane", "Injectedway", "Injectedoak", "Injectedelm",
        )

        /** Audited #1116 selections over the committed corpus (file#preorder index) — see the test KDoc. */
        // Production never runs the detector on a RECOGNIZED fixture (the rule's redact owns those frames). Audited
        // 2026-10-06: the address-block groups are the block's street line, its City, ST ZIP line and, where present,
        // the block's quoted note and short code. Audited 2026-12-07: the #1671/#1703 lone address lines below, each a
        // decoy customer value or the named accepted collateral (debug triage text on an UNKNOWN frame, never a leak).
        private val EXPECTED_HITS = listOf(
            // street, city (decoy values since #1278 scrubbed the real ones)
            "dropoff_handoff/20260128_180855_435_DROPOFF_DETAILS_PRE_ARRIVAL.json#29",
            "dropoff_handoff/20260128_180855_435_DROPOFF_DETAILS_PRE_ARRIVAL.json#30",
            // street, city, quoted note (x3 captures of one screen; decoy values since #1278)
            "dropoff_pre_arrival/20260128_183203_985_DROPOFF_DETAILS_PRE_ARRIVAL.json#29",
            "dropoff_pre_arrival/20260128_183203_985_DROPOFF_DETAILS_PRE_ARRIVAL.json#30",
            "dropoff_pre_arrival/20260128_183203_985_DROPOFF_DETAILS_PRE_ARRIVAL.json#42",
            "dropoff_pre_arrival/20260128_184326_798_DROPOFF_DETAILS_PRE_ARRIVAL.json#29",
            "dropoff_pre_arrival/20260128_184326_798_DROPOFF_DETAILS_PRE_ARRIVAL.json#30",
            "dropoff_pre_arrival/20260128_184326_798_DROPOFF_DETAILS_PRE_ARRIVAL.json#42",
            "dropoff_pre_arrival/20260128_184327_028_DROPOFF_DETAILS_PRE_ARRIVAL.json#29",
            "dropoff_pre_arrival/20260128_184327_028_DROPOFF_DETAILS_PRE_ARRIVAL.json#30",
            "dropoff_pre_arrival/20260128_184327_028_DROPOFF_DETAILS_PRE_ARRIVAL.json#42",
            // street, city (decoy values)
            "dropoff_workflow_sheet/2026-08-30_16-30-48-851__doordash__accessibility.window__UNKNOWN__1c7706.json#29",
            "dropoff_workflow_sheet/2026-08-30_16-30-48-851__doordash__accessibility.window__UNKNOWN__1c7706.json#30",
            "dropoff_workflow_sheet/2026-08-30_16-30-48-867__doordash__accessibility.window__UNKNOWN__52eccf.json#18",
            "dropoff_workflow_sheet/2026-08-30_16-30-48-867__doordash__accessibility.window__UNKNOWN__52eccf.json#19",
            // #985's sheet: street (unit included), city, quoted note, short code (decoy values)
            "timeline_task_detail/2026-07-30_19-40-07-170__doordash__accessibility.window__UNKNOWN__f7dd84.json#17",
            "timeline_task_detail/2026-07-30_19-40-07-170__doordash__accessibility.window__UNKNOWN__f7dd84.json#18",
            "timeline_task_detail/2026-07-30_19-40-07-170__doordash__accessibility.window__UNKNOWN__f7dd84.json#27",
            "timeline_task_detail/2026-07-30_19-40-07-170__doordash__accessibility.window__UNKNOWN__f7dd84.json#30",
            // #1671: a street line with no city line after it, or a one-line address (decoy customer values; the dropoff
            // ids also mask by id on an UNKNOWN frame)
            "dropoff_navigation/2026-08-02_18-00-01-999__doordash__accessibility.window__dropoff_navigation__2109db.json#16",
            "dropoff_pre_arrival/2026-06-12__doordash__dropoff_pre_arrival_711__335996.json#40",
            "dropoff_pre_arrival/2026-06-12__doordash__dropoff_pre_arrival_alcohol__f076f1.json#40",
            "order_delivery/2026-11-30_15-48-49-008__instacart__accessibility.window__UNKNOWN__2e64e9.json#41",
            "timeline_task_detail/2026-07-28_20-13-06-104__doordash__accessibility.window__UNKNOWN__c9b8d9.json#18",
            // #1727/#1726 Uber trip belt: a drop-off cross street, a nav maneuver street and the Trip Details drop-off line
            // (decoy customer values; the recognized rules mask all three by the belt)
            "active_trip/2026-11-29_19-32-24-181__uber__accessibility.window__active_trip__91d7ce.json#72",
            "active_trip/2026-11-29_20-01-34-925__uber__accessibility.window__active_trip__c0110e.json#102",
            "trip_details/2026-11-29_20-14-48-000__uber__accessibility.window__UNKNOWN__127dcc.json#167",
            // #1671 accepted collateral: a store's address (offer cards, pickup navigation, Instacart's batch-offer map pin
            // and head-to-store card)
            "batch_offer/2026-11-24_18-02-05-196__instacart__accessibility.window__UNKNOWN__e9fe03.json#49",
            "batch_offer/2026-11-25_10-49-12-135__instacart__accessibility.window__UNKNOWN__f49cfd.json#71",
            "batch_offer/2026-11-25_10-57-21-585__instacart__accessibility.window__UNKNOWN__53df40.json#44",
            "batch_offer/2026-11-25_11-10-37-776__instacart__accessibility.window__UNKNOWN__ae6580.json#49",
            "batch_offer/2026-11-25_11-10-47-661__instacart__accessibility.window__UNKNOWN__1d06bd.json#40",
            "UNKNOWN/negative/2026-09-18_14-46-44-021__doordash__accessibility.window__UNKNOWN__4ff4dc.json#53",
            "UNKNOWN/negative/2026-09-19_09-05-52-331__doordash__accessibility.window__UNKNOWN__37720a.json#49",
            "UNKNOWN/negative/2026-09-19_09-05-52-331__doordash__accessibility.window__UNKNOWN__37720a.json#54",
            "UNKNOWN/negative/2026-09-19_11-42-11-095__doordash__accessibility.window__UNKNOWN__synthetic-blank-merchant-1114.json#47",
            "UNKNOWN/negative/2026-09-19_20-38-23-395__doordash__accessibility.window__UNKNOWN__synthetic-empty-merchant-holder-1114.json#40",
            "UNKNOWN/negative/2026-09-19_20-38-23-395__doordash__accessibility.window__UNKNOWN__synthetic-empty-merchant-holder-1114.json#44",
            "offer_popup/2026-09-18_18-15-06-664__doordash__accessibility.window__offer_popup__b9a745.json#77",
            "offer_popup/2026-09-18_18-15-06-664__doordash__accessibility.window__offer_popup__b9a745.json#82",
            "offer_popup/2026-09-19_09-45-38-229__doordash__accessibility.window__offer_popup__822a68.json#44",
            "offer_popup/2026-09-19_09-45-41-384__doordash__accessibility.window__offer_popup__995bbe.json#44",
            "offer_popup/2026-09-19_11-42-11-094__doordash__accessibility.window__offer_popup__b7abab.json#47",
            "offer_popup/2026-09-19_20-38-23-394__doordash__accessibility.window__offer_popup__073fcb.json#40",
            "offer_popup/2026-09-19_20-38-23-394__doordash__accessibility.window__offer_popup__073fcb.json#45",
            "offer_popup/2026-09-19_20-38-23-396__doordash__accessibility.window__offer_popup__synthetic-nozip-address-1114.json#40",
            "offer_popup/2026-09-19_20-38-23-396__doordash__accessibility.window__offer_popup__synthetic-nozip-address-1114.json#45",
            "offer_popup/2026-09-19_20-39-03-514__doordash__accessibility.window__offer_popup__858fcf.json#48",
            "offer_popup/2026-09-19_20-39-03-514__doordash__accessibility.window__offer_popup__858fcf.json#53",
            "order_head_to_store/2026-11-30_15-22-54-452__instacart__accessibility.window__UNKNOWN__6e12df.json#36",
            "sessions/dash_end_race_2026_09_08/02_pickup_navigation.json#59",
            "sessions/gift_drop_open_job_2026_10_11/02_win_offer_popup.json#45",
            "sessions/gift_drop_open_job_2026_10_11/07_win_pickup_navigation.json#58",
            "sessions/gift_drop_open_job_2026_10_11/48_win_offer_popup.json#37",
            "sessions/multi_pickup_single_customer_2026_07_08/03_pickup_nav_willie.json#71",
            "sessions/two_pickup_stack_2026_07_05/04_pickup_navigation_billmiller.json#72",
            "sessions/two_pickup_stack_2026_07_05/06_pickup_navigation_mamamargies.json#83",
            "sessions/unassign_two_order_job_2026_10_09/05_win_pickup_navigation.json#80",
            // #1703: cross-street drop-off lines on Uber offer cards and the Trip Radar board (decoys)
            "offer/2026-07-21_18-38-01-067__uber__accessibility.window__offer__e14380.json#99",
            "offer/2026-07-21_18-38-16-682__uber__accessibility.window__offer__9e2877.json#165",
            "offer/2026-07-21_18-40-26-194__uber__accessibility.window__offer__2d8f1d.json#110",
            "offer/2026-11-20_19-30-57-400__uber__accessibility.window__UNKNOWN__3d4bd8.json#72",
            "sessions/uber_offer_churn_2026_07_21/01_sonic_variant_a_6_44.json#71",
            "sessions/uber_offer_churn_2026_07_21/02_sonic_variant_b_6_42.json#72",
            "sessions/uber_offer_churn_2026_07_21/03_sonic_variant_c_6_44.json#71",
            "trip_radar_board/2026-07-23_19-29-54-101__uber__accessibility.window__UNKNOWN__023e6c.json#202",
            "trip_radar_board/2026-07-23_19-38-20-295__uber__accessibility.window__UNKNOWN__c90e6b.json#200",
            "trip_radar_board/2026-07-23_19-39-51-895__uber__accessibility.window__UNKNOWN__5def4f.json#200",
            "trip_radar_board/2026-07-23_19-39-53-884__uber__accessibility.window__UNKNOWN__203425.json#201",
            "trip_radar_board/2026-07-23_19-39-53-884__uber__accessibility.window__UNKNOWN__203425.json#238",
            "trip_radar_board/2026-07-23_19-39-59-512__uber__accessibility.window__UNKNOWN__894217.json#203",
            "trip_radar_board/2026-07-23_20-55-47-808__uber__accessibility.window__UNKNOWN__4054f4.json#181",
            "trip_radar_board/2026-07-24_18-44-16-750__uber__accessibility.window__UNKNOWN__048045.json#184",
            "trip_radar_board/2026-07-24_19-33-07-623__uber__accessibility.window__UNKNOWN__ab527f.json#174",
            "trip_radar_board/2026-07-24_19-37-08-443__uber__accessibility.window__UNKNOWN__9c0279.json#169",
            "trip_radar_board/2026-07-24_19-37-08-443__uber__accessibility.window__UNKNOWN__9c0279.json#206",
            "trip_radar_board/2026-07-24_19-46-42-695__uber__accessibility.window__UNKNOWN__a82418.json#115",
            // #1671/#1703 accepted collateral: product lines (`2 ct …`, `1 X Dr. Pepper`, `<A> & <B>, Each`)
            "order_gather_bags/2026-11-30_16-06-34-135__instacart__accessibility.window__UNKNOWN__50b94e.json#37",
            "order_gather_bags/2026-11-30_16-06-34-135__instacart__accessibility.window__UNKNOWN__50b94e.json#41",
            "pickup_verification_items/2026-07-21_18-50-10-664__uber__accessibility.window__pickup_verification_items__c5e132.json#52",
            "shopping_wrong_item/2026-08-18_19-25-05-669__doordash__accessibility.window__shopping_wrong_item__c49b68.json#44",
        )

        /**
         * Audited raw-tree hits of the gated return-line scan: the #994 return task line on a RECOGNIZED
         * timeline fixture, a documented `CorpusDecoys` pseudonym. Production never runs the gate there (the
         * timeline rule's redact masks it; the recognized test above asserts no hit survives that redact).
         */
        private val EXPECTED_RETURN_HITS = listOf(
            "timeline/2026-08-01_12-53-16-000__doordash__accessibility.window__timeline__697a26.json",
        )

        private val OVERLAY_SECRETS = listOf(
            "Injectedname", "Injected Bistro", "Injectedfirst", "Injectedcustomer", "Injected gate", "Injected Venue",
            "Injecteddraft", "Injectedtown", "78111",
        )

        /**
         * Audited #1320 belt selections on the RAW committed trees (file to preorder indices). Reviewed 2026-12-07:
         * customer slots — the hand-written `For` and `Contact` decoys, the address line above a city line (decoys and
         * intake masks such as `[address]`), and the customer ids a fixture keeps raw on purpose; accepted collateral
         * (debug triage text only, never a leak) — the merchant's pickup instructions (`instructions_line_2_*`, which
         * every pickup rule masks first anyway), `description_text_view` chrome (Dasher Rewards, Ratings, pickup steps,
         * the unassign confirmation), the merchant's address on pickup navigation (`address_line_1`) and its suite on
         * the pickup card (`address_subpremise_line`), Instacart's Messages row title, and — the venue pair's city line,
         * masked fail-closed — a store's address on offer cards, a store number (`Taco Bell - 031396`) on the
         * multi-order confirm and the event line on the notifications list.
         */
        private val EXPECTED_BELT_HITS: Set<String> = mapOf(
            "UNKNOWN/negative/2026-09-18_14-46-44-021__doordash__accessibility.window__UNKNOWN__4ff4dc.json" to listOf(53),
            "UNKNOWN/negative/2026-09-19_09-05-52-331__doordash__accessibility.window__UNKNOWN__37720a.json" to listOf(49, 54),
            "UNKNOWN/negative/2026-09-19_11-42-11-095__doordash__accessibility.window__UNKNOWN__synthetic-blank-merchant-1114.json" to listOf(47),
            "UNKNOWN/negative/2026-09-19_20-38-23-395__doordash__accessibility.window__UNKNOWN__synthetic-empty-merchant-holder-1114.json" to listOf(40, 44),
            "dasher_rewards/dasher_rewards_about.json" to listOf(17, 79),
            "dasher_rewards/dasher_rewards_board.json" to listOf(67),
            "dropoff_customer_unavailable/2026-09-24_16-22-14-420__doordash__accessibility.window__dropoff_customer_unavailable__9537b9.json" to listOf(31),
            "dropoff_customer_unavailable/2026-09-24_16-22-31-888__doordash__accessibility.window__dropoff_customer_unavailable__d2fda2.json" to listOf(31),
            "dropoff_handoff/20260128_180855_435_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_issue_resolution/dropoff_issue_resolution.json" to listOf(32),
            "dropoff_multi_order_confirm/2026-08-28_16-50-44-596__doordash__accessibility.window__dropoff_multi_order_confirm__d205bd.json" to listOf(24),
            "dropoff_multi_order_confirm/2026-08-28_17-08-39-947__doordash__accessibility.window__dropoff_multi_order_confirm__18aa2a.json" to listOf(21),
            "dropoff_navigation/2026-08-02_18-00-01-999__doordash__accessibility.window__dropoff_navigation__2109db.json" to listOf(16),
            "dropoff_pre_arrival/2026-06-12__doordash__dropoff_pre_arrival_711__335996.json" to listOf(31, 39, 40, 42, 55),
            "dropoff_pre_arrival/2026-06-12__doordash__dropoff_pre_arrival_alcohol__f076f1.json" to listOf(31, 39, 40, 42, 56),
            "dropoff_pre_arrival/2026-08-28_16-58-20-471__doordash__accessibility.window__UNKNOWN__172c76.json" to listOf(36, 54),
            "dropoff_pre_arrival/20260128_181840_790_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_pre_arrival/20260128_182419_535_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_pre_arrival/20260128_183203_985_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30, 46),
            "dropoff_pre_arrival/20260128_184326_798_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30, 46),
            "dropoff_pre_arrival/20260128_184327_028_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30, 46),
            "dropoff_pre_arrival/20260128_195447_026_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_pre_arrival/20260128_195951_599_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_pre_arrival/20260128_200016_352_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_pre_arrival/20260128_200019_673_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_pre_arrival/20260128_200933_911_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_pre_arrival/20260128_201215_387_DROPOFF_DETAILS_PRE_ARRIVAL.json" to listOf(29, 30),
            "dropoff_workflow_sheet/2026-08-30_16-30-48-851__doordash__accessibility.window__UNKNOWN__1c7706.json" to listOf(29, 30),
            "dropoff_workflow_sheet/2026-08-30_16-30-48-867__doordash__accessibility.window__UNKNOWN__52eccf.json" to listOf(18, 19),
            "notifications_view/20260128_152007_050_NOTIFICATIONS_VIEW.json" to listOf(83),
            "notifications_view/20260128_152642_979_NOTIFICATIONS_VIEW.json" to listOf(83),
            "notifications_view/20260128_153808_469_NOTIFICATIONS_VIEW.json" to listOf(83),
            "notifications_view/20260128_181716_283_NOTIFICATIONS_VIEW.json" to listOf(83),
            "notifications_view/20260128_190359_149_NOTIFICATIONS_VIEW.json" to listOf(83),
            "offer_popup/2026-09-18_18-15-06-664__doordash__accessibility.window__offer_popup__b9a745.json" to listOf(77, 82),
            "offer_popup/2026-09-19_08-51-20-419__doordash__accessibility.window__offer_popup__87e2e3.json" to listOf(50),
            "offer_popup/2026-09-19_09-45-38-229__doordash__accessibility.window__offer_popup__822a68.json" to listOf(44),
            "offer_popup/2026-09-19_09-45-41-384__doordash__accessibility.window__offer_popup__995bbe.json" to listOf(44),
            "offer_popup/2026-09-19_11-42-11-094__doordash__accessibility.window__offer_popup__b7abab.json" to listOf(47),
            "offer_popup/2026-09-19_20-38-23-394__doordash__accessibility.window__offer_popup__073fcb.json" to listOf(40, 45),
            "offer_popup/2026-09-19_20-38-23-396__doordash__accessibility.window__offer_popup__synthetic-nozip-address-1114.json" to listOf(40),
            "offer_popup/2026-09-19_20-39-03-514__doordash__accessibility.window__offer_popup__858fcf.json" to listOf(48, 53),
            "offer_popup/2026-09-20_15-51-37-652__doordash__accessibility.window__offer_popup__7f17fd.json" to listOf(50, 58),
            "order_chat_list/2026-11-30_15-37-22-139__instacart__accessibility.window__UNKNOWN__bfb51b.json" to listOf(15),
            "order_delivery/2026-11-30_15-48-49-008__instacart__accessibility.window__UNKNOWN__2e64e9.json" to listOf(41, 42),
            "pickup_arrival/20260128_190254_267_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(50, 57),
            "pickup_arrival/20260128_190326_494_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(51, 58),
            "pickup_arrival/20260128_192306_769_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(51, 58),
            "pickup_arrival/20260128_194846_850_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(42),
            "pickup_arrival/20260128_194902_916_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(42),
            "pickup_arrival/20260128_195054_065_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(43),
            "pickup_arrival/20260128_195445_526_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(43),
            "pickup_arrival/20260128_195446_024_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(42),
            "pickup_arrival/20260128_195446_101_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(42),
            "pickup_arrival/20260128_195446_325_PICKUP_DETAILS_POST_ARRIVAL_PICKUP_SINGLE.json" to listOf(40, 42),
            "pickup_order_picker/2026-09-27_12-01-03-994__doordash__accessibility.window__pickup_order_picker__997c2d.json" to listOf(20, 23),
            "pickup_pre_arrival/20260128_173615_444_PICKUP_DETAILS_PRE_ARRIVAL.json" to listOf(52, 59),
            "pickup_pre_arrival/20260128_182948_200_PICKUP_DETAILS_PRE_ARRIVAL.json" to listOf(56),
            "pickup_pre_arrival/20260128_182949_402_PICKUP_DETAILS_PRE_ARRIVAL.json" to listOf(59),
            "pickup_pre_arrival/20260128_190229_438_PICKUP_DETAILS_PRE_ARRIVAL.json" to listOf(59, 66),
            "pickup_pre_arrival/20260128_194346_175_PICKUP_DETAILS_PRE_ARRIVAL.json" to listOf(39),
            "pickup_pre_arrival/20260128_194347_395_PICKUP_DETAILS_PRE_ARRIVAL.json" to listOf(42),
            "pickup_pre_arrival/20260128_194845_434_PICKUP_DETAILS_PRE_ARRIVAL.json" to listOf(57),
            "pickup_resolution_options/2026-09-23_15-53-12-742__doordash__accessibility.window__pickup_resolution_options__c1fbb5.json" to listOf(42),
            "pickup_select_issue/2026-06-12__doordash__pickup_select_issue__0a08a9.json" to listOf(76),
            "pickup_select_issue/2026-07-18_17-36-07-536__doordash__accessibility.window__pickup_select_issue__90e6a6.json" to listOf(69),
            "pickup_select_issue/2026-07-19_14-20-59-652__doordash__accessibility.window__pickup_select_issue__496268.json" to listOf(48),
            "pickup_steps/gopuff_bin_scan_steps.json" to listOf(21, 28, 102),
            "pickup_unassign_survey/2026-07-07__doordash__pickup_unassign_survey__59c1f1.json" to listOf(79),
            "pickup_unassigned_confirmation/2026-07-19_07-32-26-351__doordash__accessibility.window__pickup_unassigned_confirmation__61aaf3.json" to listOf(71),
            "pickup_wait_survey/2026-08-07_19-46-17-026__doordash__accessibility.window__pickup_wait_survey__7e4609.json" to listOf(20),
            "ratings/2026-03-30_07-28-18__RATINGS_VIEW__d4fb04eb.json" to listOf(12),
            "ratings/2026-03-30_07-29-21__RATINGS_VIEW__d78d9064.json" to listOf(13),
            "ratings/2026-03-30_07-29-31__RATINGS_VIEW__31a00a65.json" to listOf(20),
            "ratings/2026-04-03_16-46-30__RATINGS_VIEW__5ded012e.json" to listOf(4),
            "ratings/2026-04-20_09-20-40__RATINGS_VIEW__d4fb04eb.json" to listOf(12),
            "sessions/dash_end_race_2026_09_08/02_pickup_navigation.json" to listOf(59),
            "sessions/dash_end_race_2026_09_08/03_pickup_pre_arrival.json" to listOf(52, 59),
            "sessions/gift_drop_open_job_2026_10_11/02_win_offer_popup.json" to listOf(45),
            "sessions/gift_drop_open_job_2026_10_11/05_win_pickup_pre_arrival.json" to listOf(57, 64, 71),
            "sessions/gift_drop_open_job_2026_10_11/07_win_pickup_navigation.json" to listOf(58),
            "sessions/gift_drop_open_job_2026_10_11/10_win_pickup_pre_arrival.json" to listOf(73, 80, 87),
            "sessions/gift_drop_open_job_2026_10_11/48_win_offer_popup.json" to listOf(37),
            "sessions/multi_pickup_single_customer_2026_07_08/03_pickup_nav_willie.json" to listOf(71),
            "sessions/multi_pickup_single_customer_2026_07_08/04_pickup_pre_willie.json" to listOf(54, 61),
            "sessions/multi_pickup_single_customer_2026_07_08/06_pickup_arrival_willie_b.json" to listOf(49, 56),
            "sessions/multi_pickup_single_customer_2026_07_08/07_pickup_pre_sonic.json" to listOf(56, 63),
            "sessions/multi_pickup_single_customer_2026_07_08/09_pickup_arrival_sonic_b.json" to listOf(45, 52),
            "sessions/two_pickup_stack_2026_07_05/04_pickup_navigation_billmiller.json" to listOf(72),
            "sessions/two_pickup_stack_2026_07_05/06_pickup_navigation_mamamargies.json" to listOf(83),
            "sessions/unassign_help_2026_07_07/07_unassign_survey.json" to listOf(79),
            "sessions/unassign_two_order_job_2026_10_09/01_win_offer_popup.json" to listOf(49, 54),
            "sessions/unassign_two_order_job_2026_10_09/02_win_UNKNOWN.json" to listOf(49, 54),
            "sessions/unassign_two_order_job_2026_10_09/04_win_pickup_pre_arrival.json" to listOf(53, 60),
            "sessions/unassign_two_order_job_2026_10_09/05_win_pickup_navigation.json" to listOf(80),
            "sessions/unassign_two_order_job_2026_10_09/06_win_pickup_pre_arrival.json" to listOf(50, 57),
            "sessions/unassign_two_order_job_2026_10_09/08_win_pickup_pre_arrival.json" to listOf(53, 60),
            "sessions/unassign_two_order_job_2026_10_09/10_win_UNKNOWN.json" to listOf(35, 42),
            "sessions/unassign_two_order_job_2026_10_09/17_win_pickup_pre_arrival.json" to listOf(52),
            "sessions/unassign_two_order_job_2026_10_09/18_win_pickup_wait_survey.json" to listOf(51, 58),
            "sessions/unassign_two_order_job_2026_10_09/23_win_pickup_arrival.json" to listOf(35),
            "sessions/unassign_two_order_job_2026_10_09/30_win_pickup_wait_survey.json" to listOf(34, 40),
            "sessions/unassign_two_order_job_2026_10_09/31_win_UNKNOWN.json" to listOf(37, 44),
            "sessions/unassign_two_order_job_2026_10_09/32_win_UNKNOWN.json" to listOf(37, 44),
            "sessions/unassign_two_order_job_2026_10_09/37_win_offer_popup.json" to listOf(74),
            "sessions/unassign_two_order_job_2026_10_09/38_win_UNKNOWN.json" to listOf(45),
            "sessions/walgreens_placeholder_2026_06_21/04_dropoff_handoff.json" to listOf(29, 30),
            "timeline_task_detail/2026-07-30_19-40-07-170__doordash__accessibility.window__UNKNOWN__f7dd84.json" to listOf(17, 18),
        ).flatMap { (path, indices) -> indices.map { "$path#$it" } }.toSet()

        /** Top-level snapshot dirs the recognized-frame backstop does not own:
         *  INBOX/UNKNOWN are unrecognized; SENSITIVE is the dasher-block path. */
        private val SKIP = setOf("INBOX", "UNKNOWN", "SENSITIVE")
    }
}
