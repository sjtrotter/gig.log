package cloud.trotter.log.gig.replay

import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.SessionReplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1730 — an accepted Instacart batch's order screens (head to store, the Messages list and threads, the chat camera,
 * the delivery intro and page, gather bags) folded through the production rules and the real state machine inside a
 * live shift. The rules exist to mask the captures; they declare no `state`, so inside a shift they must move no
 * flow, mode, shift, job, task or offer, emit no event and ask for no lifecycle effect. #1731 owns the order
 * lifecycle; this pins that the privacy fix did not start it by accident.
 *
 * Hand-written correct behaviour, never `replay == db`.
 */
class InstacartOrderScreensReplayTest {

    private fun screen(folder: String, hash: String, atMs: Long): SessionReplay.ScreenInput {
        val name = java.io.File("src/test/resources/snapshots/$folder").list().orEmpty().single { it.endsWith("__$hash.json") }
        return SessionReplay.ScreenInput(SessionReplay.loadScreenFrame("snapshots/$folder/$name", atMs))
    }

    private fun instacart(step: SessionReplay.ReplayStep) = step.stateAfter.regions.platforms[Platform.Instacart]

    @Test
    fun `the order screens inside a live shift move nothing`() {
        val shiftOpen = screen("online", LOOKING_FOR_BATCHES, T0)
        val order = ORDER.mapIndexed { i, (folder, hash) -> screen(folder, hash, T0 + 10_000L * (i + 1)) }
        val steps = SessionReplay.reduceMixed(listOf(shiftOpen) + order)
        assertEquals("one step per frame", 1 + order.size, steps.size)

        val open = instacart(steps.first()) ?: throw AssertionError("no Instacart region after the online frame")
        assertEquals(Mode.Online, open.mode)
        val session = open.session ?: throw AssertionError("the online frame opens the shift")
        val flow = steps.first().stateAfter.regions.flow.flow

        steps.drop(1).forEachIndexed { i, step ->
            val (folder, hash) = ORDER[i]
            assertEquals("$hash recognizes", "instacart.screen.$folder", step.observation.ruleId)
            assertEquals("$hash: no event", emptyList<Any>(), step.events)
            val lifecycle = step.effects.filter { it::class in LIFECYCLE_EFFECTS }
            assertTrue("$hash: no lifecycle effect, got $lifecycle", lifecycle.isEmpty())
            assertEquals("$hash: the flow stays", flow, step.stateAfter.regions.flow.flow)
            val region = instacart(step) ?: throw AssertionError("$hash: the Instacart region vanished")
            assertEquals("$hash: the mode stays", Mode.Online, region.mode)
            assertEquals("$hash: the same shift", session.sessionId, region.session?.sessionId)
            assertEquals("$hash: the shift's pay stays", session.runningEarnings, region.session?.runningEarnings)
            assertNull("$hash: no job", region.activeJob)
            assertNull("$hash: no task", region.activeTask)
            assertEquals("$hash: no retired task", emptyList<Any>(), region.recentTasks)
            assertEquals("$hash: no offer", emptyList<Any>(), region.pendingOffers)
            assertEquals("$hash: nothing pooled", emptyList<Any>(), region.offerPool)
            assertNull("$hash: no graced commit", region.pendingDestructive)
            assertNull("$hash: no graced mode resume", region.pendingModeResume)
        }
        assertEquals("one shift start", 1, steps.flatMap { it.events }.count { it.type == AppEventType.DASH_START })
    }

    private companion object {
        const val T0 = 1_796_000_000_000L
        const val LOOKING_FOR_BATCHES = "f09216"

        /** The fielded order in capture order: (folder, fixture hash). */
        val ORDER = listOf(
            "order_head_to_store" to "6e12df",
            "order_chat_list" to "bfb51b",
            "order_chat_thread" to "2a8993",
            "order_chat_thread" to "d5101a",
            "order_chat_camera" to "06c468",
            "order_chat_thread" to "963475",
            "order_delivery_intro" to "afd95e",
            "order_delivery" to "2e64e9",
            "order_gather_bags" to "50b94e",
        )

        val LIFECYCLE_EFFECTS = setOf(
            AppEffect.LogEvent::class, AppEffect.StartSession::class, AppEffect.EndSession::class,
            AppEffect.EvaluateOffer::class, AppEffect.SpeakOffer::class, AppEffect.PostOfferNotification::class,
            AppEffect.CancelOfferNotification::class, AppEffect.PostOfferChat::class, AppEffect.RecordShopRate::class,
            AppEffect.RecordItemsPerUnitRatio::class, AppEffect.EvaluateArrival::class, AppEffect.PerformRuleAction::class,
            AppEffect.StartOdometer::class, AppEffect.StopOdometer::class,
        )
    }
}
