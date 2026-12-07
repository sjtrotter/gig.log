package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.PlatformAppVersions
import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.capture.schema.UiNodeSchema
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File

/**
 * #1727 / #1726 — the Uber trip belt: six redact entries every non-sensitive Uber screen rule declares, because the
 * trip view, the Earnings pages and the idle map share one window and any rule can win a frame carrying another
 * surface's nodes. The belt masks the Trip Details static-map URL (coordinates), the `Customer note:` text, the
 * navigation instruction line, the street the dasher is on, and the add-on offer card's drop-off line.
 *
 * The fixtures are the 2026-11-29 captures with synthetic stand-ins for every customer value (`123 Sample Oak`,
 * `Sample Grass`, `Please use the side door.`, `Sample Rd & Example Ln, Sample City`, `Sample Oak` / `Example Clf`
 * drop-off lines, coordinates `30.00000` / `-97.00000`). Assertions read the envelope the real [CaptureWriter] writes.
 */
class UberTripBeltRedactTest {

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

    private fun fixture(dir: String, hash: String): UiNode {
        val folder = File("src/test/resources/$dir")
        val name = folder.list().orEmpty().singleOrNull { it.endsWith("__$hash.json") }
            ?: error("fixture $dir/*__$hash.json is missing; this test's subject moved or was pruned")
        return TestResourceLoader.loadNode(File(folder, name))
    }

    private fun match(node: UiNode) = ruleset.matchFirst(node, platformWire = WIRE)

    private fun event(tree: UiNode) = PipelineEvent.Screen(
        timestamp = 1_000L,
        tree = tree,
        snapshot = TreeSnapshot(tree, packageName = PACKAGE),
        packageName = PACKAGE,
    )

    /** The envelope the real [CaptureWriter] writes for [tree], classified by the real classifier. */
    private fun envelope(tree: UiNode): String {
        val bus = RecordingBus()
        CaptureWriter(bus, PipelineStats()).captureScreen(classifier.classify(event(tree)), event(tree), redaction)
        return bus.envelopes.single()
    }

    private fun payloadOf(envelope: String): UiNode =
        TestResourceLoader.nodeFromElement(Json.parseToJsonElement(envelope).jsonObject.getValue("payload"))

    private fun assertMasked(label: String, tree: UiNode, ruleId: String, raw: List<String>, kept: List<String>) {
        assertEquals("$label: classification", ruleId, match(tree)?.ruleId)
        val source = UiNodeSchema.serialize(tree)
        raw.forEach { assertTrue("$label: teeth, the frame must carry '$it'", source.contains(it)) }
        val json = envelope(tree)
        raw.forEach { assertFalse("$label: '$it' persisted in the envelope", json.contains(it)) }
        kept.forEach { assertTrue("$label: '$it' is not customer data and must stay", json.contains(it)) }
        assertEquals("$label: the masked envelope must still recognize", ruleId, match(payloadOf(json))?.ruleId)
    }

    @Test
    fun `the 11-29 trip frames stay active_trip, and the envelope keeps no street, note or cross street (#1727)`() {
        assertMasked(
            "c0110e (drop-off leg)", fixture(ACTIVE_TRIP_DIR, "c0110e"), ACTIVE_TRIP,
            raw = listOf("123 Sample Oak", "Sample Grass", "Please use the side door."),
            kept = listOf("Customer note: [redacted]", "Olive Garden", "Drop off 1 order", "Trip Planner"),
        )
        assertMasked(
            "f267b2 (arrived)", fixture(ACTIVE_TRIP_DIR, "f267b2"), ACTIVE_TRIP,
            raw = listOf("Please use the side door."),
            kept = listOf("Customer note: [redacted]", "Olive Garden", "Drop off 1 order"),
        )
        assertMasked(
            "91d7ce (add-on card in the trip view)", fixture(ACTIVE_TRIP_DIR, "91d7ce"), ACTIVE_TRIP,
            raw = listOf("Sample Rd & Example Ln", "Sample City"),
            kept = listOf("Potbelly Sandwich Works (281 & Encino DT | 496)", "+ \$9.50", "+ 8 min (+ 0.4 mi) total", "Add a delivery"),
        )
    }

    /**
     * The same add-on card once its Accept button draws: the offer rule outranks `active_trip` and wins the frame, so
     * it must mask the trip view it was drawn in.
     */
    @Test
    fun `the add-on offer card drawn over the trip masks the trip view when the offer rule wins (#1727)`() {
        val card = fixture(ACTIVE_TRIP_DIR, "91d7ce")
        val tree = card.copy(children = card.children + underlay() + UiNode(className = BUTTON, text = "Accept"))
            .restoreParents()
        assertMasked(
            "91d7ce + Accept + trip view", tree, OFFER,
            raw = STAND_INS + "Sample Rd & Example Ln",
            kept = listOf("Customer note: [redacted]", "Potbelly Sandwich Works (281 & Encino DT | 496)", "+ \$9.50"),
        )
    }

    /**
     * The fielded drop-off card (c0110e) with its masked destination slots given plaintext back: the nav destination
     * views, the card's id-less street and name lines, the name label, and a map pin carrying the address in its
     * description. Once the add-on card's Accept draws over it, the offer rule wins, and it and every belt member
     * must mask what `active_trip` masks.
     */
    @Test
    fun `the drop-off card's destination stays masked whichever belt rule wins the frame (#1727)`() {
        for (street in STREETS) {
            val trip = restoreDestination(fixture(ACTIVE_TRIP_DIR, "c0110e"), street)
            val pinAddress = "$street, $CITY_LINE"
            val pin = UiNode(className = FRAME, viewIdResourceName = "$UBER_ID/map_marker_pin_head", contentDescription = pinAddress)
            val card = UiNode(
                className = FRAME,
                viewIdResourceName = "$UBER_ID/primary_touch_area",
                children = listOf("Add a delivery", "+ \$9.50", "Sample Rd & Example Ln, Sample City", "Accept")
                    .map { UiNode(className = TEXT_VIEW, text = it) },
            )
            val combined = trip.copy(children = trip.children + pin + card).restoreParents()
            val raw = listOf(street, CITY_LINE, NAME, pinAddress)
            assertMasked("c0110e restored ($street) + add-on card", combined, OFFER, raw = raw, kept = listOf("Olive Garden", "Drop off 1 order"))
            for (rule in beltMembers) {
                val id = rule.getValue("id").jsonPrimitive.content
                val masked = UiNodeSchema.serialize(ruleset.ruleById(id)!!.redact.apply(combined))
                for (v in raw) assertFalse("$id: '$v' survived the redact", masked.contains(v))
            }
        }
    }

    /** The belt's street-line entry takes a capitalized or numbered street, not a trip time, a count or an item line. */
    @Test
    fun `the belt's id-less street line masks streets and keeps times, counts and items`() {
        val streets = STREETS + listOf("123 N Main St", "7610 Sample")
        val kept = listOf("40 min (17.5 mi) total", "33 min 12 sec", "12 points earned", "2 X Cheeseburger", "9 items")
        val frame = UiNode(className = FRAME, children = (streets + kept).map { UiNode(className = TEXT_VIEW, text = it) })
            .restoreParents()
        val masked = UiNodeSchema.serialize(ruleset.ruleById(TRIP_DETAILS)!!.redact.apply(frame))
        for (s in streets) assertFalse("'$s' survived", masked.contains(s))
        for (k in kept) assertTrue("'$k' must stay", masked.contains(k))
    }

    /** [tree]'s masked destination slots, given synthetic plaintext ([street], [CITY_LINE], [NAME]); the fixture must carry each. */
    private fun restoreDestination(tree: UiNode, street: String): UiNode {
        val byId = mapOf(
            "ub__nav_address_view_poi_text" to street,
            "ub__nav_address_view_address_text" to CITY_LINE,
            "key_info_label" to NAME,
        )
        val idLess = mapOf(STREET_MASK to street, NAME_MASK to NAME)
        var restored = 0
        fun go(n: UiNode): UiNode {
            val suffix = n.viewIdResourceName?.substringAfterLast('/')
            val text = n.text
            val plain = when {
                text == null || !text.startsWith("[redacted") -> null
                suffix != null -> byId[suffix]
                else -> idLess[text]
            }
            if (plain != null) restored++
            return (if (plain != null) n.copy(text = plain) else n).copy(children = n.children.map { go(it) })
        }
        return go(tree).restoreParents().also {
            assertEquals("teeth: every destination slot of the fixture was restored", 5, restored)
        }
    }

    @Test
    fun `Trip Details frames keep no drop-off street and no coordinates in any envelope field (#1726)`() {
        assertMasked(
            "127dcc", fixture(TRIP_DETAILS_DIR, "127dcc"), TRIP_DETAILS,
            raw = listOf("Sample Oak", "lat%3A", "30.00000", "-97.00000", "map?width"),
            kept = listOf("\$27.94", "\$22.00", "5.17 mi", "33 min 12 sec", "Olive Garden", "The estimate for this trip was \$26.53"),
        )
        assertMasked(
            "5e5f48 (bottom nav drawn)", fixture(TRIP_DETAILS_FIXTURE_DIR, "5e5f48"), TRIP_DETAILS,
            raw = listOf("Example Clf", "lat%3A", "30.00000", "-97.00000", "map?width"),
            kept = listOf("\$10.47", "\$8.97", "1.74 mi", "18 min 2 sec", "Potbelly Sandwich Works (281 & Encino DT | 496)"),
        )
        assertMasked(
            "3b7c57 (loading)", fixture(TRIP_DETAILS_DIR, "3b7c57"), TRIP_DETAILS,
            raw = emptyList(),
            kept = listOf("Trip Details"),
        )
    }

    /** The belt's source of truth is `trip_details`' redact block: the page carries the belt and nothing else. */
    private val rulesJson: List<JsonObject> by lazy {
        Json.parseToJsonElement(File(TestRulesetFactory.rulesDir, "uber.json").readText())
            .jsonObject.getValue("screens").jsonArray.map { it.jsonObject }
    }

    private fun withoutComments(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.filterKeys { it != "comment" }.mapValues { withoutComments(it.value) })
        is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(e.map(::withoutComments))
        else -> e
    }

    private fun redactEntries(rule: JsonObject): List<JsonElement> =
        (rule["redact"] as? kotlinx.serialization.json.JsonArray).orEmpty().map(::withoutComments)

    private val beltMembers: List<JsonObject> by lazy {
        rulesJson.filterNot { rule ->
            (rule["parse"] as? JsonObject)?.get("as")?.let { (it as? JsonPrimitive)?.content } == "sensitive"
        }
    }

    @Test
    fun `every non-sensitive Uber screen rule declares the whole trip belt`() {
        val belt = redactEntries(rulesJson.single { it.getValue("id").jsonPrimitive.content == TRIP_DETAILS })
        assertTrue("the belt must not be empty", belt.isNotEmpty())
        val memberIds = beltMembers.map { it.getValue("id").jsonPrimitive.content }
        assertTrue(
            "the members must include the surfaces this belt exists for: $memberIds",
            memberIds.containsAll(listOf(OFFER, ACTIVE_TRIP, TRIP_DETAILS, ACTIVITY_FEED, "uber.screen.splash")),
        )
        val missing = beltMembers.mapNotNull { rule ->
            val entries = redactEntries(rule)
            val absent = belt.filterNot { it in entries }
            if (absent.isEmpty()) null else "${rule.getValue("id").jsonPrimitive.content} misses $absent"
        }
        assertEquals(
            "every non-sensitive Uber screen rule must carry uber.screen.trip_details' redact entries verbatim " +
                "(comments aside); the trip view, the Earnings pages and the idle map share one window",
            emptyList<String>(),
            missing,
        )
    }

    /**
     * Presence is not coverage: an earlier entry of a member's block could claim a belt node first and keep part of
     * it. Each member's compiled redact runs over the trip view's nodes, text- and description-borne.
     */
    @Test
    fun `each member's compiled redact masks the whole trip view and leaves the chrome`() {
        val frame = UiNode(className = FRAME, children = underlay() + CHROME.map { UiNode(className = TEXT_VIEW, text = it) })
            .restoreParents()
        for (rule in beltMembers) {
            val id = rule.getValue("id").jsonPrimitive.content
            val masked = UiNodeSchema.serialize(ruleset.ruleById(id)!!.redact.apply(frame))
            for (s in STAND_INS) assertFalse("$id: '$s' survived the redact", masked.contains(s))
            assertTrue("$id: the note label stays, the note masks plain", masked.contains("Customer note: [redacted]\""))
            for (c in CHROME) assertTrue("$id: chrome '$c' must stay", masked.contains(c))
        }
    }

    private fun underlay(): List<UiNode> = listOf(
        UiNode(className = TEXT_VIEW, viewIdResourceName = "$UBER_ID/ub__nav_maneuver_text", text = "123 Sample Oak"),
        UiNode(className = TEXT_VIEW, viewIdResourceName = "$UBER_ID/ub__current_street_name_tv", text = "Sample Grass"),
        UiNode(className = TEXT_VIEW, text = "Customer note: Please use the side door."),
        UiNode(className = FRAME, contentDescription = "Customer note: Ring the bell twice"),
        UiNode(className = TEXT_VIEW, text = "Sample Rd & Example Ln, Sample City"),
        UiNode(className = TEXT_VIEW, text = "Sample Oak, Sample City, TX, USA"),
        UiNode(className = IMAGE, text = MAP_URL),
        UiNode(className = IMAGE, contentDescription = MAP_URL),
    )

    private companion object {
        const val WIRE = "uber"
        val PACKAGE = requireNotNull(Platform.Uber.packageName)
        const val UBER_ID = "com.ubercab.driver:id"
        const val TEXT_VIEW = "android.widget.TextView"
        const val BUTTON = "android.widget.Button"
        const val FRAME = "android.widget.FrameLayout"
        const val IMAGE = "android.widget.Image"

        const val OFFER = "uber.screen.offer"
        const val ACTIVE_TRIP = "uber.screen.active_trip"
        const val TRIP_DETAILS = "uber.screen.trip_details"
        const val ACTIVITY_FEED = "uber.screen.activity_feed"

        const val ACTIVE_TRIP_DIR = "snapshots/active_trip"
        const val TRIP_DETAILS_DIR = "snapshots/trip_details"
        const val TRIP_DETAILS_FIXTURE_DIR = "fixtures/uber_trip_details"

        /** A named street and two numbered ones; active_trip's own digit-led street entry masks all three. */
        val STREETS = listOf("456 Example Ave", "123 5th St", "123 N 5th St")
        const val CITY_LINE = "Sample City, TX"
        const val NAME = "Casey T."

        /** c0110e's masks on the card's id-less street line (the same token as the nav view's) and name line. */
        const val STREET_MASK = "[redacted:b9be]"
        const val NAME_MASK = "[redacted:db21]"


        const val MAP_URL = "map?width=360&height=200&marker=lat%3A30.00000%24lng%3A-97.00000%24icon%3Acar-dropoff-pin.png"

        /** Every customer value the synthetic trip view carries; none may survive a member's redact. */
        val STAND_INS = listOf(
            "123 Sample Oak", "Sample Grass", "side door", "Ring the bell", "Example Ln", "Sample City",
            "lat%3A", "30.00000", "-97.00000",
        )

        val CHROME = listOf("Drop off 1 order", "Olive Garden", "\$27.94", "Trip Planner")
    }
}
