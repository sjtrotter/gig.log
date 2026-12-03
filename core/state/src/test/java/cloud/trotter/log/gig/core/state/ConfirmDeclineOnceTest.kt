package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.accessibility.BoundingBox
import cloud.trotter.log.gig.domain.pipeline.NodeRef
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OfferSurface
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #1097 — one automatic confirm-decline tap per sheet opening. The sheet is admitted more than once per decline; each
 * admitted frame used to arm its own SETTLE_UI tap (two denial WARNs per decline on the 09-08 dash). A frame inside
 * the first arm's settle wait re-aims the one pending tap. Folded through the real stepper and `EffectMap`.
 */
class ConfirmDeclineOnceTest {

    private val button = NodeRef(
        viewIdSuffix = null, text = "Decline offer", classNameHint = "android.view.View",
        boundsInScreen = BoundingBox(0, 900, 1080, 1000), pathFingerprint = "fp/confirm",
    )

    /** The settle wait the arm itself uses, from the platform's grace config. */
    private val settle = RS.effectMap.graceConfig.forPlatform(Platform.DoorDash).expandSettleMs

    private fun online() = PlatformRegion(
        platform = Platform.DoorDash,
        mode = Mode.Online,
        session = Session("S1", startedAt = 100L),
        lastActedFlow = Flow.Idle,
    )

    /** The confirm-decline sheet over the presented offer; [bound] = the rule's optional button binding resolved. */
    private fun sheet(at: Long, bound: Boolean = true) = Observation.Screen(
        timestamp = at, captureId = "cap-$at", ruleId = "doordash.screen.offer_popup_confirm_decline",
        metadata = ReplayMetadata.EMPTY, flow = Flow.OfferPresented, modeHint = Mode.Online,
        parsed = ParsedFields.None, offerSurface = OfferSurface.DECLINE_CONFIRM,
        targets = if (bound) mapOf(RuleAction.CONFIRM_DECLINE.targetBindName to button) else emptyMap(),
    )

    private fun fire(at: Long) = Observation.Timeout(
        timestamp = at, type = TimeoutType.SETTLE_UI, targetPlatform = Platform.DoorDash,
        payload = ObservationPayload.DeferredAction(
            action = RuleAction.CONFIRM_DECLINE.wire, platform = Platform.DoorDash.wire,
            ruleId = "doordash.screen.offer_popup_confirm_decline", target = button,
        ),
    )

    private fun ReceiptFold.confirmArmEffects(): List<Pair<Long, AppEffect.ScheduleTimeout>> = effects
        .mapNotNull { (at, e) -> (e as? AppEffect.ScheduleTimeout)?.let { at to it } }
        .filter { (_, e) ->
            e.type == TimeoutType.SETTLE_UI &&
                (e.payload as? ObservationPayload.DeferredAction)?.action == RuleAction.CONFIRM_DECLINE.wire
        }

    private fun ReceiptFold.confirmArms(): List<Long> = confirmArmEffects().map { it.first }

    @Test
    fun `two sheet frames more than one settle wait apart arm one tap`() {
        // The 09-08 shape: frames 633 ms apart, the second after the first arm already fired.
        val first = 41_656L
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(first))
            .step(fire(first + settle))
            .step(sheet(first + settle + 133L))
        assertEquals(listOf(first), f.confirmArms())
        assertEquals(first, f.region.presentedOffer()?.confirmDeclineArmedAt)
    }

    @Test
    fun `a frame inside the first arm's settle wait re-aims the same pending timer`() {
        val first = 41_000L
        val second = first + settle / 2
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(first))
            .step(sheet(second))
        val arms = f.confirmArmEffects()
        assertEquals(listOf(first, second), arms.map { it.first })
        // The engine keys timers by (type, platform), so the second arm replaces the first: one tap.
        assertEquals(1, arms.map { (_, e) -> e.type to e.platform }.distinct().size)
        assertEquals(Platform.DoorDash, arms.last().second.platform)
        assertEquals("aimed and timed by the fresher frame", second + settle, arms.last().second.deadlineMs)
        assertEquals("the latch is not re-stamped", first, f.region.presentedOffer()?.confirmDeclineArmedAt)
        // The window is anchored to the first arm, so it cannot slide.
        f.step(sheet(first + settle + 10L))
        assertEquals(listOf(first, second), f.confirmArms())
    }

    @Test
    fun `a first sheet frame without the button binding arms nothing and the populated re-render arms`() {
        // The ddb1d4 render: the sheet is admitted before its optional binding resolves.
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_000L, bound = false))
        assertEquals(emptyList<Long>(), f.confirmArms())
        assertNull("recognizing the sheet is not an arm", f.region.presentedOffer()?.confirmDeclineArmedAt)
        f.step(sheet(41_400L)).step(fire(41_400L + settle)).step(sheet(41_400L + settle + 100L))
        assertEquals(listOf(41_400L), f.confirmArms())
        assertEquals(41_400L, f.region.presentedOffer()?.confirmDeclineArmedAt)
    }

    @Test
    fun `a second offer presentation's sheet arms again`() {
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_000L))
            .step(fire(41_000L + settle))
            .step(sheet(41_000L + settle + 200L))
        val first = checkNotNull(f.region.presentedOffer()).instanceKey
        f.step(RS.screen(Flow.Idle, 43_000L)).step(RS.offerScreen(90_000L, "h2", store = "Store C"))
        assertNull("a new presentation starts unlatched", f.region.presentedOffer()?.confirmDeclineArmedAt)
        assertNotEquals(first, f.region.presentedOffer()?.instanceKey)
        f.step(sheet(91_000L)).step(fire(91_000L + settle)).step(sheet(91_000L + settle + 200L))
        assertEquals(listOf(41_000L, 91_000L), f.confirmArms())
    }

    @Test
    fun `the card coming back clears the latch, so a reopened sheet arms again`() {
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_000L))
            .step(fire(41_000L + settle))
            // The dasher cancels the sheet: the same offer's card is back.
            .step(RS.offerScreen(43_000L, "h1"))
        assertNull(f.region.presentedOffer()?.confirmDeclineArmedAt)
        f.step(sheet(44_000L))
        assertEquals(listOf(41_000L, 44_000L), f.confirmArms())
        assertEquals(44_000L, f.region.presentedOffer()?.confirmDeclineArmedAt)
    }

    @Test
    fun `recovery drops the latch so the next live sheet frame arms`() {
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_000L))
        val restored = RS.appState(f.region, Flow.OfferPresented).recoveryHygiene(nowMs = 60_000L)
        val region = restored.regions.platforms.getValue(Platform.DoorDash)
        assertNull(region.presentedOffer()?.confirmDeclineArmedAt)
        val g = ReceiptFold(region, Flow.OfferPresented).step(sheet(61_000L))
        assertEquals(listOf(61_000L), g.confirmArms())
    }

    @Test
    fun `the reducer latches a bound frame over a presented offer and clears on a later card frame`() {
        val presented = ReceiptFold(online()).step(RS.offerScreen(40_000L, "h1")).region
        assertEquals(presented, latchConfirmDeclineArm(presented, sheet(41_000L, bound = false)))
        assertEquals(online(), latchConfirmDeclineArm(online(), sheet(41_000L)))
        val latched = latchConfirmDeclineArm(presented, sheet(41_000L))
        assertEquals(41_000L, latched.presentedOffer()?.confirmDeclineArmedAt)
        assertEquals(41_000L, latchConfirmDeclineArm(latched, sheet(42_000L)).presentedOffer()?.confirmDeclineArmedAt)
        val cardBack = latched.copy(pendingOffers = latched.pendingOffers.map { it.copy(lastCardFrameAt = 42_000L) })
        assertNull(latchConfirmDeclineArm(cardBack, fire(42_100L)).presentedOffer()?.confirmDeclineArmedAt)
    }
}
