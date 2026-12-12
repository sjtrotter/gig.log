package cloud.trotter.log.gig.feature.bubble.hud

import cloud.trotter.log.gig.domain.offer.story.LimitHit
import cloud.trotter.log.gig.domain.offer.story.LimitKind
import cloud.trotter.log.gig.domain.offer.story.OfferFixtures
import cloud.trotter.log.gig.domain.offer.story.RuleHit
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import cloud.trotter.log.gig.core.designsystem.text.EMPTY_VALUE
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.model.offer.OfferBadge
import cloud.trotter.log.gig.feature.bubble.MutableClock
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfferCardTest {
    @get:Rule val compose = createComposeRule()
    private val clock = MutableClock(4_000)
    private lateinit var locale: Locale
    private val f = OfferFixtures
    private fun standard() = mapOffer(f.pending(), null, f.config)

    @Before fun setup() {
        locale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        compose.mainClock.autoAdvance = false
    }
    @After fun cleanup() { Locale.setDefault(locale) }
    private fun show(model: OfferCardModel = standard(), accept: () -> Unit = {}, decline: () -> Unit = {}) {
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides clock) {
                    Box(Modifier.fillMaxSize()) { OfferCard(model, accept, decline) }
                }
            }
        }
        settle()
    }
    private fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(100) }
    private fun tick(at: Long) {
        compose.runOnIdle { clock.millis = at }
        settle()
        compose.mainClock.advanceTimeBy(2_000)
    }
    private fun value(tag: String, text: String) = compose.onNode(
        hasText(text) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)

    @Test fun `countdown ticks down once a second`() {
        show()
        value("offer.countdown", "0:27").assertExists()
        tick(5_000)
        value("offer.countdown", "0:26").assertExists()
        tick(31_000)
        value("offer.countdown", "0:00").assertExists()
        tick(90_000)
        value("offer.countdown", "0:00").assertExists()
    }
    @Test fun `hero shows gross pay with cents small`() {
        show()
        val whole = value("offer.hero", "11")
        val fraction = value("offer.hero", ".75")
        whole.assertExists()
        fraction.assertExists()
        val wholeLayout = mutableListOf<TextLayoutResult>()
        val fractionLayout = mutableListOf<TextLayoutResult>()
        whole.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(wholeLayout) }
        fraction.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(fractionLayout) }
        assertTrue(fractionLayout.single().layoutInput.style.fontSize.value < wholeLayout.single().layoutInput.style.fontSize.value)
    }
    @Test fun `pay bar pills read net and cost`() {
        show()
        value("offer.bar", "$8.29").assertExists()
        value("offer.bar", "net").assertExists()
        value("offer.bar", "$3.46").assertExists()
        value("offer.bar", "cost").assertExists()
        compose.onNodeWithTag("offer.bar").assertContentDescriptionEquals("Net $8.29, cost $3.46")
    }
    @Test fun `loss bar shows the loss pill`() {
        val p = f.pending(f.offer().copy(payAmount = 6.0), f.evaluation().copy(netPayAmount = -1.67))
        show(mapOffer(p, null, f.config))
        value("offer.bar", "$1.67").assertExists()
        value("offer.bar", "loss").assertExists()
        compose.onNodeWithTag("offer.bar").assertContentDescriptionEquals("Loss $1.67, cost $7.67")
    }
    @Test fun `distance unknown shows the flat bar and em dash rates`() {
        show(mapOffer(f.pending(f.offer().copy(distanceMiles = null)), null, f.config))
        value("offer.bar", "distance unknown").assertExists()
        GaugeKind.entries.forEach { kind ->
            compose.onAllNodes(hasText(EMPTY_VALUE) and hasAnyAncestor(hasTestTag("offer.gauge.$kind")),
                useUnmergedTree = true).assertCountEquals(if (kind == GaugeKind.ITEM) 1 else 2)
        }
        compose.onNodeWithTag("offer.ring").assertDoesNotExist()
    }
    @Test fun `gauges show denominators and rates with units`() {
        show()
        listOf("31", "min", "$16", "/hr").forEach { value("offer.gauge.HOUR", it).assertExists() }
        listOf("6.4", "mi", "$1.30", "/mi").forEach { value("offer.gauge.MILE", it).assertExists() }
        listOf("12", "items", "69¢", "/ea").forEach { value("offer.gauge.ITEM", it).assertExists() }
        compose.onNodeWithTag("offer.gauge.ITEM").assertContentDescriptionEquals("Item target comes from your hourly target")
    }
    @Test fun `gauge state says above or below target`() {
        show()
        compose.onNodeWithTag("offer.gauge.HOUR").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Below target"))
        compose.onNodeWithTag("offer.gauge.ITEM").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Above target"))
    }
    @Test fun `trip line draws one store per pickup and one house per drop`() {
        val o = f.offer().copy(orders = listOf(f.order(), f.order()))
        show(mapOffer(f.pending(o), null, f.config))
        compose.onAllNodesWithTag("offer.trip.node").assertCountEquals(4)
        compose.onAllNodesWithContentDescription("Pickup").assertCountEquals(1)
        compose.onAllNodesWithContentDescription("Drop-off").assertCountEquals(2)
    }
    @Test fun `accept and decline call their lambdas`() {
        var accepted = 0
        var declined = 0
        show(accept = { accepted++ }, decline = { declined++ })
        compose.onNodeWithTag("offer.accept").performClick()
        compose.onNodeWithTag("offer.decline").performClick()
        compose.runOnIdle { assertEquals(1, accepted); assertEquals(1, declined) }
    }
    @Test fun `combined add on shows the added chip, the job facts and the deltas`() {
        show(mapOffer(f.pending(f.addon()), f.job(), f.config))
        compose.onNodeWithText("Add-on").assertExists()
        compose.onNodeWithText("+$7.00 added").assertExists()
        compose.onNodeWithText("was 60").assertDoesNotExist()
        value("offer.gauge.MILE", "+2.1").assertExists()
        value("offer.gauge.ITEM", "+3").assertExists()
        compose.onNodeWithTag("offer.addon.tiles").assertDoesNotExist()
    }
    @Test fun `fallback add on shows four delta tiles and the added job note`() {
        show(mapOffer(f.pending(f.addon()), null, f.config))
        listOf("12", "2.1", "2", "15").forEach { value("offer.addon.tiles", it).assertExists() }
        compose.onNodeWithText("Added to your current job. The delivery app shows only what it adds.").assertExists()
        compose.onNodeWithTag("offer.ring").assertDoesNotExist()
        compose.onNodeWithTag("offer.bar").assertDoesNotExist()
        GaugeKind.entries.forEach { compose.onNodeWithTag("offer.gauge.$it").assertDoesNotExist() }
    }
    @Test fun `rule badge reads the matching preference`() {
        show(mapOffer(f.pending(), null, f.config.copy(allowShopping = false)))
        compose.onNodeWithText("Shopping off").assertExists()
        compose.onNodeWithTag("offer.ring").assertDoesNotExist()
    }
    @Test fun `offer badge copy uses sentence case`() {
        val o = f.offer().copy(badges = setOf(OfferBadge.HIGH_PAYING))
        show(mapOffer(f.pending(o), null, f.config))
        compose.onNodeWithText("High paying").assertExists()
        compose.onNodeWithText("Shop and deliver").assertExists()
    }
    @Test fun `unparsed pay shows an unknown hero`() {
        show(mapOffer(f.pending(f.offer().copy(payAmount = null)), null, f.config))
        value("offer.hero", EMPTY_VALUE).assertExists()
        compose.onNodeWithText("$0.00").assertDoesNotExist()
    }
    @Test fun `no countdown anchor draws no countdown`() {
        show(mapOffer(f.pending().copy(countdownExpiresAt = null), null, f.config))
        compose.onNodeWithTag("offer.countdown").assertDoesNotExist()
    }
    @Test fun `offer state writes settle before the countdown clock advances`() {
        val state = mutableStateOf(standard())
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides clock) { OfferCard(state.value, {}, {}) }
            }
        }
        settle()
        compose.runOnIdle { state.value = mapOffer(f.pending().copy(countdownExpiresAt = 41_000), null, f.config) }
        settle()
        tick(5_000)
        value("offer.countdown", "0:36").assertExists()
    }

    @Test fun `card sections run bar then trip then gauges then badges`() {
        show()
        val bar = compose.onNodeWithTag("offer.bar", useUnmergedTree = true).getBoundsInRoot().top
        val trip = compose.onAllNodesWithTag("offer.trip.node", useUnmergedTree = true).onFirst().getBoundsInRoot().top
        val gauge = compose.onNodeWithTag("offer.gauge.HOUR", useUnmergedTree = true).getBoundsInRoot().top
        val badges = compose.onNodeWithTag("offer.badges", useUnmergedTree = true).getBoundsInRoot().top
        org.junit.Assert.assertTrue("$bar < $trip < $gauge < $badges", bar < trip && trip < gauge && gauge < badges)
    }
    @Test fun `badges render without a clock`() {
        compose.setContent {
            GigLogTheme { OfferBadges(listOf(OfferBadgeModel.Platform(OfferBadge.HIGH_PAYING),
                OfferBadgeModel.Shop, OfferBadgeModel.AddOn)) }
        }
        settle()
        compose.onNodeWithTag("offer.badges").assertExists()
        listOf("High paying", "Shop and deliver", "Add-on").forEach { compose.onNodeWithText(it).assertExists() }
    }
    @Test fun `limit badges render the limit in the order given`() {
        compose.setContent {
            GigLogTheme { OfferBadges(listOf(OfferBadgeModel.Rule(RuleHit.BLOCKED_STORE),
                OfferBadgeModel.Limit(LimitHit(LimitKind.NET, 7.0)), OfferBadgeModel.Limit(LimitHit(LimitKind.DISTANCE, 10.0)),
                OfferBadgeModel.Limit(LimitHit(LimitKind.ITEMS, 30.0)), OfferBadgeModel.Rule(RuleHit.PROTECT_RATE))) }
        }
        settle()
        val labels = listOf("Blocked store", "Net under $7.00", "Over 10.0 mi", "Over 30 items", "Protect acceptance rate")
        val bounds = labels.map { compose.onNodeWithText(it).assertExists().getBoundsInRoot() }
        assertTrue("badges keep their order", bounds.zipWithNext().all { (a, b) -> a.top < b.top || (a.top == b.top && a.left < b.left) })
    }
    @Test fun `overflow descriptions pluralize more stops`() {
        val overflow = mutableStateOf(1)
        compose.setContent { GigLogTheme { TripLine(TripLineModel(listOf(TripNode(TrackIcon.NAV_PIN, overflow = overflow.value)))) } }
        settle()
        compose.onNodeWithContentDescription("1 more stop").assertExists()
        compose.runOnIdle { overflow.value = 2 }
        settle()
        compose.onNodeWithContentDescription("2 more stops").assertExists()
    }

}
