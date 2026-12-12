package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1726 — Uber's Trip Details page and Earnings Activity feed are recognize-and-redact rules: no state, no parse, no
 * bind. Their anchors are the page's own header (Trip Details) and title (Activity Feed), because the containers they
 * live in (`trip_details_container`, `webview_root_layout`) sit empty on the home dashboard. Over-match is the
 * dangerous direction: a frame these rules claim leaves the UNKNOWN path and its backstops, and a banking frame they
 * claimed would not reach `sensitive.catchall`.
 */
class UberTripDetailsRecognitionTest {

    private val ruleset = TestRulesetFactory.screenRuleset

    private fun match(node: UiNode) = ruleset.matchFirst(node, platformWire = WIRE)

    private fun frames(dir: String) = TestResourceLoader.loadSnapshots(dir).also {
        assertTrue("$dir must not be empty", it.isNotEmpty())
    }

    @Test
    fun `every committed page frame is its rule, with no flow, mode, parse, target or effect`() {
        for ((dir, ruleId) in PAGE_DIRS) {
            for ((file, node, _) in frames(dir)) {
                val result = match(node) ?: throw AssertionError("$dir/$file classified UNKNOWN")
                assertEquals("$dir/$file", ruleId, result.ruleId)
                assertNull("$dir/$file: no flow", result.flow)
                assertNull("$dir/$file: no mode", result.modeHint)
                assertNull("$dir/$file: no parse", result.shape)
                assertTrue("$dir/$file: no target", result.targets.isEmpty())
                assertTrue("$dir/$file: no effect", result.effects.isEmpty())
            }
        }
    }

    @Test
    fun `the home dashboard's empty page containers claim neither page`() {
        val frame = TestResourceLoader.loadNode(File(HOME_DASHBOARD_NEGATIVE))
        val ids = frame.ids()
        assertTrue("teeth: the frame carries both containers", ids.any { it.endsWith("trip_details_container") })
        assertTrue("teeth: the frame carries both containers", ids.any { it.endsWith("webview_root_layout") })
        assertNull(match(frame)?.ruleId)
    }

    @Test
    fun `a page anchor alone never claims a frame`() {
        val header = UiNode(className = TEXT_VIEW, text = "Trip Details", contentDescription = "Trip Details Header")
        val cases = mapOf(
            "container with a 'Trip details' link, no page header" to listOf(
                container("trip_details_container"), UiNode(className = BUTTON, text = "Trip details"),
            ),
            "page header with no container" to listOf(header),
            "container with the header text but not the header" to listOf(
                container("trip_details_container"), UiNode(className = TEXT_VIEW, text = "Trip Details"),
            ),
            "web view with another page's title" to listOf(
                container("webview_root_layout"), UiNode(className = TEXT_VIEW, text = "Uber | Help"),
            ),
            "Activity Feed title outside the web view" to listOf(UiNode(className = TEXT_VIEW, text = "Uber | Activity Feed")),
        )
        for ((label, children) in cases) {
            val ruleId = match(UiNode(className = FRAME, children = children).restoreParents())?.ruleId
            assertTrue("$label: claimed by $ruleId", ruleId !in PAGE_DIRS.values)
        }
    }

    /**
     * No committed frame outside the two page folders is claimed by either rule, under the Uber partition, whatever
     * platform captured it (the negative corpus included).
     */
    @Test
    fun `no other committed corpus frame is claimed by either page rule`() {
        val pageFolders = PAGE_DIRS.keys.map { it.removePrefix("snapshots/") }
        val dirs = File("src/test/resources/snapshots").listFiles { f -> f.isDirectory }.orEmpty().map { it.name }
            .filter { it !in setOf("INBOX", "UNKNOWN") && it !in pageFolders } + "UNKNOWN/negative"
        var scanned = 0
        val claimed = mutableListOf<String>()
        for (dir in dirs) {
            for ((file, node, _) in TestResourceLoader.loadSnapshots("snapshots/$dir")) {
                scanned++
                val ruleId = match(node)?.ruleId
                if (ruleId in PAGE_DIRS.values) claimed += "$dir/$file -> $ruleId"
            }
        }
        assertTrue("the scan must read the corpus ($scanned frames)", scanned > 500)
        assertEquals(emptyList<String>(), claimed)
    }

    /**
     * The DoorDash earnings precedent (#1670, `EarningsCatchallParityTest`): an Earnings page rule outranks
     * `sensitive.catchall`, so it rejects every catchall term and a banking-shaped frame falls through to the block.
     * A rule cannot reference another rule's list, so each carries a copy, pinned here.
     */
    @Test
    fun `the Uber Earnings page rules reject exactly sensitive catchall's terms`() {
        val catchall = allTextContainsAny(rule(CATCHALL).getValue("require")).single()
        assertTrue("the pin is worthless if the catchall lists no terms", catchall.isNotEmpty())
        for (id in EARNINGS_PAGES) {
            assertEquals("$id must reject sensitive.catchall's terms, byte for byte and in order", listOf(catchall), allTextContainsAny(rule(id).getValue("reject")))
        }
    }

    @Test
    fun `a Trip Details frame carrying a catchall term is blocked, not recognized`() {
        val (_, page, _) = frames(TRIP_DETAILS_DIR).single { it.first.endsWith("__127dcc.json") }
        assertEquals("the subject must be the page on its own", TRIP_DETAILS, match(page)?.ruleId)
        for (term in allTextContainsAny(rule(CATCHALL).getValue("require")).single()) {
            val ruleId = match(page.copy(children = page.children + UiNode(className = TEXT_VIEW, text = term)).restoreParents())?.ruleId
            assertTrue("'$term' on the Trip Details page classified $ruleId; it must be blocked", ruleId?.startsWith("uber.screen.sensitive.") == true)
        }
    }

    private val rulesJson: List<JsonObject> by lazy {
        Json.parseToJsonElement(File(TestRulesetFactory.rulesDir, "uber.json").readText())
            .jsonObject.getValue("screens").jsonArray.map { it.jsonObject }
    }

    private fun rule(id: String): JsonObject = rulesJson.single { it.getValue("id").jsonPrimitive.content == id }

    private fun allTextContainsAny(element: JsonElement): List<List<String>> {
        val found = mutableListOf<List<String>>()
        fun walk(e: JsonElement) {
            when (e) {
                is JsonObject -> {
                    (e["allTextContainsAny"] as? JsonArray)?.let { arr -> found += arr.map { it.jsonPrimitive.content } }
                    e.values.forEach(::walk)
                }
                is JsonArray -> e.forEach(::walk)
                else -> Unit
            }
        }
        walk(element)
        return found
    }

    private fun UiNode.ids(): List<String> = listOfNotNull(viewIdResourceName) + children.flatMap { it.ids() }

    private fun container(id: String) = UiNode(className = FRAME, viewIdResourceName = "com.ubercab.driver:id/$id")

    private companion object {
        const val WIRE = "uber"
        const val TEXT_VIEW = "android.widget.TextView"
        const val BUTTON = "android.widget.Button"
        const val FRAME = "android.widget.FrameLayout"

        const val TRIP_DETAILS = "uber.screen.trip_details"
        const val CATCHALL = "uber.screen.sensitive.catchall"
        const val TRIP_DETAILS_DIR = "snapshots/trip_details"

        val PAGE_DIRS = mapOf(
            TRIP_DETAILS_DIR to TRIP_DETAILS,
            "fixtures/uber_trip_details" to TRIP_DETAILS,
            "snapshots/activity_feed" to "uber.screen.activity_feed",
        )

        val EARNINGS_PAGES = listOf(TRIP_DETAILS, "uber.screen.activity_feed", "uber.screen.earnings_activity")

        const val HOME_DASHBOARD_NEGATIVE =
            "src/test/resources/snapshots/UNKNOWN/negative/" +
                "2026-07-21_20-22-17-778__uber__accessibility.window__home_dashboard__d50161.json"
    }
}
