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
 * #1097 — one automatic confirm-decline tap is armed per offer presentation. The sheet is admitted before and after
 * the dasher's own tap; each admitted frame used to arm its own SETTLE_UI tap (two denial WARNs per decline on the
 * 09-08 dash). Folded through the real stepper and `EffectMap`.
 */
class ConfirmDeclineOnceTest {

    private val button = NodeRef(
        viewIdSuffix = null, text = "Decline offer", classNameHint = "android.view.View",
        boundsInScreen = BoundingBox(0, 900, 1080, 1000), pathFingerprint = "fp/confirm",
    )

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

    private fun ReceiptFold.confirmArms(): List<Long> = effects
        .filter { (_, e) ->
            e is AppEffect.ScheduleTimeout && e.type == TimeoutType.SETTLE_UI &&
                (e.payload as? ObservationPayload.DeferredAction)?.action == RuleAction.CONFIRM_DECLINE.wire
        }
        .map { it.first }

    @Test
    fun `two admitted sheet frames for one presentation arm one tap`() {
        // The 09-08 shape: the second frame lands after the first arm already fired.
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_656L))
            .step(fire(42_161L))
            .step(sheet(42_289L))
        assertEquals(listOf(41_656L), f.confirmArms())
        assertEquals(41_656L, f.region.presentedOffer()?.confirmDeclineArmedAt)
    }

    @Test
    fun `a first sheet frame without the button binding arms nothing and the populated re-render arms once`() {
        // The ddb1d4 render: the sheet is admitted before its optional binding resolves.
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_000L, bound = false))
        assertEquals(emptyList<Long>(), f.confirmArms())
        assertNull("recognizing the sheet is not an arm", f.region.presentedOffer()?.confirmDeclineArmedAt)
        f.step(sheet(41_400L)).step(sheet(41_700L))
        assertEquals(listOf(41_400L), f.confirmArms())
        assertEquals(41_400L, f.region.presentedOffer()?.confirmDeclineArmedAt)
    }

    @Test
    fun `a second offer presentation's sheet arms again`() {
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_000L))
            .step(fire(41_500L))
            .step(sheet(41_700L))
        val first = checkNotNull(f.region.presentedOffer()).instanceKey
        f.step(RS.screen(Flow.Idle, 43_000L)).step(RS.offerScreen(90_000L, "h2", store = "Store C"))
        assertNull("a new presentation starts unlatched", f.region.presentedOffer()?.confirmDeclineArmedAt)
        assertNotEquals(first, f.region.presentedOffer()?.instanceKey)
        f.step(sheet(91_000L)).step(fire(91_500L)).step(sheet(91_700L))
        assertEquals(listOf(41_000L, 91_000L), f.confirmArms())
    }

    @Test
    fun `an enrich of the same presentation keeps the latch`() {
        val f = ReceiptFold(online())
            .step(RS.offerScreen(40_000L, "h1"))
            .step(sheet(41_000L))
            .step(RS.offerScreen(41_800L, "h1"))
        assertEquals(41_000L, f.region.presentedOffer()?.confirmDeclineArmedAt)
        f.step(sheet(42_500L))
        assertEquals(listOf(41_000L), f.confirmArms())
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
    fun `the reducer latches only a bound frame over a presented offer`() {
        val presented = ReceiptFold(online()).step(RS.offerScreen(40_000L, "h1")).region
        assertEquals(presented, latchConfirmDeclineArm(presented, sheet(41_000L, bound = false)))
        assertEquals(online(), latchConfirmDeclineArm(online(), sheet(41_000L)))
        val latched = latchConfirmDeclineArm(presented, sheet(41_000L))
        assertEquals(41_000L, latched.presentedOffer()?.confirmDeclineArmedAt)
        assertEquals(41_000L, latchConfirmDeclineArm(latched, sheet(42_000L)).presentedOffer()?.confirmDeclineArmedAt)
    }
}
