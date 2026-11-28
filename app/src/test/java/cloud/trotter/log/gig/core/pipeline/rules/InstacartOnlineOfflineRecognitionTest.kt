package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1712 — Instacart Shopper's first ruleset (`matchers/rules-unbound/instacart.json5`, debug build only), pinned
 * against the fielded Shop frames, with the mode each rule claims (the parse golden does not record it).
 *
 * - `instacart.screen.online` claims online on the "Looking for batches..." eyebrow and on "Looking for a batch",
 *   the first frames after a Go online tap, which draw no eyebrow yet and may still draw the Go online button.
 * - `instacart.screen.offline` claims offline on the Go online button, never on absence, and rejects both online
 *   anchors because the button stays drawn for about a second after the tap.
 * - The eyebrow's "Offline — Unable to look for batches" variant claims no mode: it is drawn while the slider still
 *   shows, so it is not a shift end.
 * - `instacart.click.go_online` claims the shopper's own tap on the offline screen.
 * - The selfie-check container and the physical-card promo sit on most Shop frames and are never blocked.
 *
 * The UNKNOWN half lives in `snapshots/UNKNOWN/negative/` (NegativeCorpusStaysUnknownTest); this class adds the
 * no-mode checks on those frames.
 */
class InstacartOnlineOfflineRecognitionTest {

    private fun snapshot(folder: String, filename: String): UiNode {
        val file = File("src/test/resources/snapshots/$folder/$filename")
        if (!file.isFile) error("fixture $folder/$filename is missing; this test's subject moved or was pruned")
        return TestResourceLoader.loadNode(file)
    }

    private fun classify(node: UiNode) = TestRulesetFactory.screenRuleset.matchFirst(node, platformWire = WIRE)

    private fun click(name: String): Pair<UiNode, String?> {
        val file = File("src/test/resources/clicks/instacart/$name")
        if (!file.isFile) error("click fixture $name is missing")
        val payload = Json.parseToJsonElement(file.readText()).jsonObject.getValue("payload").jsonObject
        return TestResourceLoader.nodeFromElement(payload.getValue("node")) to payload["screenTarget"]?.jsonPrimitive?.content
    }

    @Test
    fun `every online frame is instacart online, flow idle, mode online`() {
        ONLINE_FRAMES.forEach { file ->
            val result = classify(snapshot(ONLINE, file)) ?: throw AssertionError("$file classified UNKNOWN")
            assertEquals(file, ONLINE_ID, result.ruleId)
            assertEquals(file, Flow.Idle, result.flow)
            assertEquals(file, Mode.Online, result.modeHint)
        }
    }

    @Test
    fun `every offline frame is instacart offline, flow idle, mode offline`() {
        OFFLINE_FRAMES.forEach { file ->
            val result = classify(snapshot(OFFLINE, file)) ?: throw AssertionError("$file classified UNKNOWN")
            assertEquals(file, OFFLINE_ID, result.ruleId)
            assertEquals(file, Flow.Idle, result.flow)
            assertEquals(file, Mode.Offline, result.modeHint)
        }
    }

    @Test
    fun `the first frame after a Go online tap is online although the Go online button is still drawn`() {
        val node = snapshot(ONLINE, AFTER_TAP_WITH_BUTTON)
        assertTrue("precondition: the button is still drawn", node.findAll { it.viewIdResourceName?.endsWith("lfw_go_online_button") == true }.isNotEmpty())
        assertEquals(ONLINE_ID, classify(node)?.ruleId)
        assertEquals(ONLINE_ID, classify(snapshot(ONLINE, AFTER_TAP_ALONE))?.ruleId)
    }

    @Test
    fun `no negative frame claims a mode`() {
        NEGATIVE_FRAMES.forEach { file ->
            val result = classify(snapshot(NEGATIVE, file))
            assertNull("$file must stay UNKNOWN, got ${result?.ruleId}", result)
        }
    }

    @Test
    fun `the Offline - Unable to look for batches eyebrow claims no mode`() {
        val node = snapshot(NEGATIVE, UNABLE_TO_LOOK)
        assertTrue(
            "precondition: the frame carries the offline eyebrow",
            node.findAll { it.text?.startsWith("Offline") == true && it.viewIdResourceName?.endsWith("eyebrow_title") == true }.isNotEmpty(),
        )
        val result = classify(node)
        assertNull("got ${result?.ruleId} with mode ${result?.modeHint}", result?.modeHint)
        assertNotEquals(ONLINE_ID, result?.ruleId)
        assertNotEquals(OFFLINE_ID, result?.ruleId)
    }

    @Test
    fun `the Go online taps classify as go_online on the offline screen`() {
        GO_ONLINE_TAPS.forEach { name ->
            val (node, _) = click(name)
            val result = TestRulesetFactory.clickRuleset.matchFirst(node, platformWire = WIRE, screenTarget = OFFLINE)
            assertEquals(name, GO_ONLINE_ID, result?.ruleId)
            assertEquals(name, "go_online", result?.intent)
        }
    }

    @Test
    fun `a Go online tap off the offline screen claims nothing`() {
        val (node, _) = click(GO_ONLINE_TAPS.first())
        for (target in listOf(ONLINE, null)) {
            assertNotEquals("$target", GO_ONLINE_ID, TestRulesetFactory.clickRuleset.matchFirst(node, platformWire = WIRE, screenTarget = target)?.ruleId)
        }
    }

    @Test
    fun `the selfie-check container and the physical-card promo are not blocked`() {
        val frames = (ONLINE_FRAMES.map { ONLINE to it } + OFFLINE_FRAMES.map { OFFLINE to it } + NEGATIVE_FRAMES.map { NEGATIVE to it })
        var selfie = 0
        var promo = 0
        frames.forEach { (folder, file) ->
            val node = snapshot(folder, file)
            if (node.findAll { it.viewIdResourceName?.endsWith("selfie_check_view") == true }.isNotEmpty()) selfie++
            if (node.findAll { it.text?.contains("physical card") == true }.isNotEmpty()) promo++
            val ruleId = classify(node)?.ruleId
            assertFalse("$folder/$file was blocked as sensitive ($ruleId)", ruleId?.contains("sensitive") == true)
        }
        assertTrue("vacuity: the selfie-check container must be on the checked frames ($selfie)", selfie >= 10)
        assertTrue("vacuity: the physical-card promo must be on the checked frames ($promo)", promo >= 9)
    }

    @Test
    fun `an Instacart payout screen is blocked`() {
        fun screen(vararg texts: String) = UiNode(children = texts.map { UiNode(text = it) }).restoreParents()
        for (node in listOf(screen("Cash out", "$41.20"), screen("Bank account", "Routing number"), screen("Card number"))) {
            val result = classify(node)
            assertTrue("got ${result?.ruleId}", result?.ruleId?.startsWith("instacart.screen.sensitive") == true)
        }
    }

    private fun UiNode.findAll(predicate: (UiNode) -> Boolean): List<UiNode> =
        (if (predicate(this)) listOf(this) else emptyList()) + children.flatMap { it.findAll(predicate) }

    private companion object {
        const val WIRE = "instacart"
        const val ONLINE = "online"
        const val OFFLINE = "offline"
        const val NEGATIVE = "UNKNOWN/negative"

        const val ONLINE_ID = "instacart.screen.online"
        const val OFFLINE_ID = "instacart.screen.offline"
        const val GO_ONLINE_ID = "instacart.click.go_online"

        const val AFTER_TAP_WITH_BUTTON = "2026-11-22_09-53-30-898__instacart__accessibility.window__UNKNOWN__3e1dd9.json"
        const val AFTER_TAP_ALONE = "2026-11-23_09-59-33-974__instacart__accessibility.window__UNKNOWN__06ea19.json"
        const val UNABLE_TO_LOOK = "2026-11-23_17-07-42-867__instacart__accessibility.window__UNKNOWN__317474.json"

        val ONLINE_FRAMES = listOf(
            "2026-11-22_09-32-09-898__instacart__accessibility.window__UNKNOWN__f09216.json",
            AFTER_TAP_WITH_BUTTON,
            AFTER_TAP_ALONE,
            "2026-11-23_02-02-51-911__instacart__accessibility.window__UNKNOWN__70174b.json",
            "2026-11-24_18-01-55-788__instacart__accessibility.window__UNKNOWN__0c64a6.json",
            "2026-11-24_18-02-11-665__instacart__accessibility.window__UNKNOWN__e9281c.json",
            "2026-11-24_18-02-34-143__instacart__accessibility.window__UNKNOWN__d3280f.json",
            "2026-11-25_10-57-08-446__instacart__accessibility.window__UNKNOWN__5ec89b.json",
            "2026-11-25_11-27-06-245__instacart__accessibility.window__UNKNOWN__fc63ec.json",
            "2026-11-25_13-32-51-409__instacart__accessibility.window__UNKNOWN__e508d7.json",
        )

        val OFFLINE_FRAMES = listOf(
            "2026-11-22_09-53-22-372__instacart__accessibility.window__UNKNOWN__c34557.json",
            "2026-11-22_09-53-30-106__instacart__accessibility.window__UNKNOWN__55cfad.json",
            "2026-11-22_12-22-58-724__instacart__accessibility.window__UNKNOWN__318ea6.json",
            "2026-11-23_10-00-57-548__instacart__accessibility.window__UNKNOWN__de8f66.json",
            "2026-11-24_18-03-59-191__instacart__accessibility.window__UNKNOWN__158173.json",
            "2026-11-25_10-47-42-472__instacart__accessibility.window__UNKNOWN__7b82fd.json",
            "2026-11-25_13-32-51-868__instacart__accessibility.window__UNKNOWN__acac52.json",
        )

        val NEGATIVE_FRAMES = listOf(
            "2026-11-22_09-53-21-499__instacart__accessibility.window__UNKNOWN__29b1c4.json",
            "2026-11-22_09-54-19-628__instacart__accessibility.window__UNKNOWN__16cad9.json",
            "2026-11-22_12-25-20-602__instacart__accessibility.window__UNKNOWN__98b4f8.json",
            "2026-11-22_12-25-25-662__instacart__accessibility.window__UNKNOWN__5d91e8.json",
            "2026-11-22_12-27-12-800__instacart__accessibility.window__UNKNOWN__03af8e.json",
            "2026-11-23_02-00-43-642__instacart__accessibility.window__UNKNOWN__8ebf58.json",
            "2026-11-23_12-23-19-899__instacart__accessibility.window__UNKNOWN__f7d036.json",
            UNABLE_TO_LOOK,
            "2026-11-25_11-27-26-586__instacart__accessibility.window__UNKNOWN__27c63f.json",
        )

        val GO_ONLINE_TAPS = listOf(
            "2026-11-22_09-53-30-064__instacart__accessibility.click__UNKNOWN__dd3d44.json",
            "2026-11-24_18-00-43-312__instacart__accessibility.click__UNKNOWN__83a765.json",
            "2026-11-25_10-47-43-081__instacart__accessibility.click__UNKNOWN__ad91ef.json",
        )
    }
}
