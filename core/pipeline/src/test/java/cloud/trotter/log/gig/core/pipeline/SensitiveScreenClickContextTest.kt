package cloud.trotter.log.gig.core.pipeline

import android.content.Context
import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.core.pipeline.rules.JsonRuleInterpreter
import cloud.trotter.log.gig.core.pipeline.rules.RuleFile
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.domain.capability.RuleCapabilityGrants
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.ParsedFields
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

/**
 * #1693: a tap on a SENSITIVE screen must not be classified against the screen the dasher opened it
 * from. The sensitive frame blocks its platform's click context, so a `screenIs` click rule cannot
 * match and the click capture inherits no screen redact, until the next non-sensitive screen of
 * that platform replaces the block. Context-free click rules still classify, and another
 * platform's context is untouched.
 */
class SensitiveScreenClickContextTest {

    private class RecordingBus : CaptureBus {
        val envelopes = mutableListOf<String>()
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String? { envelopes += envelopeJson; return captureId }
    }

    private val interpreter = JsonRuleInterpreter(mock<Context>(), mock<RuleCapabilityGrants>())
    private val classifier = ObservationClassifier(
        interpreter,
        object : ReplayMetadataProvider { override fun current() = ReplayMetadata.EMPTY },
        PlatformAppVersions.NONE,
    )
    private val bus = RecordingBus()
    private val writer = CaptureWriter(bus, PipelineStats())

    /** Per platform: a sensitive rule, screen X (`order_card`) whose redact masks `order_note`, a noise
     * rule, a `screenIs: order_card` click rule on the confirm button and a context-free click rule. */
    private fun ruleFile(platform: String, platformId: String, balanceText: String) = RuleFile.Bundled(
        "rules/$platform.json",
        """
        {
          "format_version": 2,
          "platform_id": "$platformId",
          "screens": [
            { "id": "$platform.screen.sensitive.known", "priority": 0, "overrideable": false,
              "parse": { "as": "sensitive" }, "require": { "exists": { "hasText": "$balanceText" } } },
            { "id": "$platform.screen.order_card", "priority": 10, "intent": "order_card",
              "require": { "exists": { "hasIdSuffix": "order_card_root" } },
              "redact": [ { "find": { "hasIdSuffix": "order_note" } } ] },
            { "id": "$platform.screen.loading", "priority": 20,
              "parse": { "as": "noise" }, "require": { "exists": { "hasText": "Loading spinner" } } }
          ],
          "clicks": [
            { "id": "$platform.click.order_confirm", "priority": 10, "intent": "order_verified",
              "screenIs": "order_card", "require": { "hasIdSuffix": "confirm_button" } },
            { "id": "$platform.click.help", "priority": 20, "intent": "open_chat",
              "require": { "hasIdSuffix": "help_button" } }
          ]
        }
        """.trimIndent(),
    )

    private suspend fun goLive() = interpreter.loadBundled(
        listOf(
            ruleFile("doordash", "doordash.driver", "Available Balance"),
            ruleFile("uber", "uber.driver", "Uber Wallet Balance"),
        ),
    )

    private fun screen(pkg: String, tree: UiNode): PipelineEvent.Screen {
        val rooted = tree.restoreParents()
        return PipelineEvent.Screen(
            timestamp = 1_000L, tree = rooted,
            snapshot = TreeSnapshot(tree = rooted, packageName = pkg), packageName = pkg,
        )
    }

    /** Screen X: the order card, a customer note its rule masks, and the confirm button. */
    private fun orderCard(pkg: String) = screen(
        pkg,
        UiNode(
            viewIdResourceName = "$pkg:id/order_card_root",
            children = listOf(
                UiNode(viewIdResourceName = "$pkg:id/order_note", text = "Zebra42"),
                UiNode(viewIdResourceName = "$pkg:id/confirm_button", text = "Confirm", isClickable = true),
            ),
        ),
    )

    /** A sensitive screen whose own button shares X's confirm id (fake digits). */
    private fun balanceSheet(pkg: String, balanceText: String) = screen(
        pkg,
        UiNode(
            children = listOf(
                UiNode(text = balanceText),
                UiNode(text = "\$12.34"),
                UiNode(viewIdResourceName = "$pkg:id/confirm_button", text = "Confirm", isClickable = true),
            ),
        ),
    )

    /** The tapped node: a confirm button carrying a node X's redact would mask. */
    private fun confirmTap(pkg: String) = PipelineEvent.Click(
        timestamp = 2_000L,
        node = UiNode(
            viewIdResourceName = "$pkg:id/confirm_button",
            isClickable = true,
            children = listOf(UiNode(viewIdResourceName = "$pkg:id/order_note", text = "Zebra42")),
        ),
        packageName = pkg,
    )

    private fun helpTap(pkg: String) = PipelineEvent.Click(
        timestamp = 2_000L,
        node = UiNode(viewIdResourceName = "$pkg:id/help_button", text = "Help", isClickable = true),
        packageName = pkg,
    )

    private fun assertSensitive(event: PipelineEvent.Screen) =
        assertTrue(classifier.classify(event).parsed is ParsedFields.SensitiveFields)

    @Test
    fun `a tap on a sensitive screen does not classify against the screen it was opened from`() = runTest {
        goLive()
        assertEquals("order_card", classifier.classify(orderCard(DD)).target)
        assertEquals(
            "control: on X the tap matches X's click rule",
            "order_verified", classifier.classify(confirmTap(DD)).target,
        )

        assertSensitive(balanceSheet(DD, "Available Balance"))
        val click = classifier.classifyFrame(confirmTap(DD))

        assertEquals(UNKNOWN_TARGET, click.observation.target)
        assertNull(click.observation.ruleId)
        assertNull(click.observation.screenTarget)
        assertNull(click.observation.screenRuleId)
        assertSame("no screen generation to mask with", RuleGeneration.EMPTY, click.redaction)
    }

    @Test
    fun `a context-free click rule still classifies on a sensitive screen`() = runTest {
        goLive()
        classifier.classify(orderCard(DD))
        assertSensitive(balanceSheet(DD, "Available Balance"))

        val click = classifier.classify(helpTap(DD))
        assertEquals("open_chat", click.target)
        assertNull(click.screenTarget)
    }

    @Test
    fun `the next admitted screen restores click context`() = runTest {
        goLive()
        classifier.classify(orderCard(DD))
        assertSensitive(balanceSheet(DD, "Available Balance"))
        assertEquals(UNKNOWN_TARGET, classifier.classify(confirmTap(DD)).target)

        // An UNKNOWN frame is not an admitted screen: the block holds.
        classifier.classify(screen(DD, UiNode(text = "Something new")))
        assertEquals(UNKNOWN_TARGET, classifier.classify(confirmTap(DD)).target)

        classifier.classify(orderCard(DD))
        val click = classifier.classify(confirmTap(DD))
        assertEquals("order_verified", click.target)
        assertEquals("order_card", click.screenTarget)
        assertEquals("doordash.screen.order_card", click.screenRuleId)
    }

    @Test
    fun `a noise frame neither lifts the block nor replaces an admitted context`() = runTest {
        goLive()
        val loading = screen(DD, UiNode(text = "Loading spinner"))
        classifier.classify(orderCard(DD))
        assertTrue(classifier.classify(loading).parsed is ParsedFields.NoiseFields)
        assertEquals("noise keeps X's context", "order_verified", classifier.classify(confirmTap(DD)).target)

        assertSensitive(balanceSheet(DD, "Available Balance"))
        classifier.classify(loading)
        val click = classifier.classifyFrame(confirmTap(DD))
        assertEquals("noise keeps the block", UNKNOWN_TARGET, click.observation.target)
        assertNull(click.observation.screenRuleId)
        assertSame(RuleGeneration.EMPTY, click.redaction)
    }

    @Test
    fun `a sensitive screen on one platform leaves another platform's context untouched`() = runTest {
        goLive()
        classifier.classify(orderCard(DD))
        classifier.classify(orderCard(UBER))
        assertSensitive(balanceSheet(DD, "Available Balance"))

        val uberClick = classifier.classify(confirmTap(UBER))
        assertEquals("order_verified", uberClick.target)
        assertEquals("order_card", uberClick.screenTarget)
        assertEquals("uber.screen.order_card", uberClick.screenRuleId)
        assertEquals(UNKNOWN_TARGET, classifier.classify(confirmTap(DD)).target)
    }

    @Test
    fun `the click capture on a sensitive screen carries no previous screen's context or redact`() = runTest {
        goLive()
        classifier.classify(orderCard(DD))
        assertSensitive(balanceSheet(DD, "Available Balance"))
        val tap = confirmTap(DD)
        val classified = classifier.classifyFrame(tap)
        val click = classified.observation

        writer.captureClick(click, tap, click.screenTarget, click.screenRuleId, classified.redaction)
        val envelope = bus.envelopes.single()
        assertFalse("no screen target from X: $envelope", envelope.contains("order_card"))
        assertFalse("no mask from X's redact: $envelope", envelope.contains("[redacted:"))
    }

    @Test
    fun `the sensitive-marker scan still drops a click capture with no screen context`() = runTest {
        goLive()
        classifier.classify(orderCard(DD))
        assertSensitive(balanceSheet(DD, "Available Balance"))
        val tap = PipelineEvent.Click(
            timestamp = 2_000L,
            node = UiNode(viewIdResourceName = "$DD:id/confirm_button", text = "Transfer out", isClickable = true),
            packageName = DD,
        )
        val classified = classifier.classifyFrame(tap)
        val click = classified.observation
        assertNull(click.screenRuleId)

        writer.captureClick(click, tap, click.screenTarget, click.screenRuleId, classified.redaction)
        assertTrue("dropped on the marker, never written", bus.envelopes.isEmpty())
    }

    private companion object {
        const val DD = "com.doordash.driverapp"
        const val UBER = "com.ubercab.driver"
    }
}
