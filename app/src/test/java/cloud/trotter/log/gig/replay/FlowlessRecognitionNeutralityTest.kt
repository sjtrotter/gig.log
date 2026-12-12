package cloud.trotter.log.gig.replay

import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.SessionReplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #995 review F7 — **"recognize-only" does NOT mean "state-inert", and this pins what it does mean.**
 *
 * The claim originally written on `doordash.screen.pickup_receipt_scan` ("recognize-only, so it is
 * inert to the state machine") is mechanically FALSE, and it matters enough to get right:
 * `AccessibilityPipeline.output()` drops UNKNOWN frames *before* the state machine, so giving a
 * previously-UNKNOWN surface a rule genuinely changes behaviour — those frames now
 *  (a) reach the state machine as `Observation.Screen`s at all, and
 *  (b) update `FrameGate`'s `lastIdentity`, changing which *subsequent* frames are admitted.
 * "No `state` block" only means the rule contributes no flow and no `modeHint`; it does not mean
 * the frame is invisible. The #498 phantom-offer guards are the standing counterexample class —
 * state that keys off *what the previous frame was* can be moved by a frame that declares nothing.
 *
 * So the honest property is **neutrality, not invisibility**: a recognized frame carrying no flow
 * and no modeHint must leave the session/task lifecycle exactly as it found it. That is what the
 * two new receipt-scan surfaces need to be true, and it is cheap to assert end-to-end through the
 * REAL classifier + REAL [cloud.trotter.log.gig.core.state.StateMachine] rather than argued in a
 * comment.
 *
 * Deliberately NOT in `AllMatchersSuite`: that suite is the fast recognition-only loop (no state
 * machine, per the root CLAUDE.md), and this test folds through the state machine.
 */
class FlowlessRecognitionNeutralityTest {

    @Test
    fun `geofence refusal declares navigation without a mode hint (#1315)`() {
        // This refusal is no longer flowless: its different screen clears a completion witness.
        val frames = SessionReplay.loadSession("snapshots/dropoff_geofence_warning")
        assertTrue(frames.isNotEmpty())
        val observations = SessionReplay.replayRecognition(frames)
        observations.forEach { obs ->
            assertEquals("doordash.screen.dropoff_geofence_warning", obs.ruleId)
            assertEquals(Flow.TaskDropoffNavigation, obs.flow)
            assertEquals(null, obs.modeHint)
        }
    }


    @Test
    fun `the receipt-scan frames recognize, carry no flow, and leave PlatformRegion untouched (#995)`() {
        assertFlowlessAndNeutral("snapshots/pickup_receipt_scan", "doordash.screen.pickup_receipt_scan")
    }

    /**
     * #985 — the same property for the Timeline order-detail sheet, the second recognize-only
     * surface added purely to give a leaking frame a `redact` block. It is asserted for the same
     * reason: the rule buys the privacy fix by making previously-UNKNOWN frames reach the state
     * machine, and "it declares no `state`" is a claim about the JSON, not about behaviour.
     */
    @Test
    fun `the timeline task-detail frames recognize, carry no flow, and leave PlatformRegion untouched (#985)`() {
        assertFlowlessAndNeutral(
            "snapshots/timeline_task_detail",
            "doordash.screen.timeline_task_detail",
        )
    }

    /**
     * #1058 — the third recognize-only surface, and the same reason again: DoorDash 8.93.7's
     * id-LESS drop-off workflow sheet shipped a full street line, a unit number and the
     * customer's quoted note (with a door code in it) to UNKNOWN captures, and the only control
     * for a fully id-less surface is a rule that recognizes it and declares a `redact`. The rule
     * declares no `state` deliberately — whether this sheet is 8.93.7's replacement for the
     * id-bearing arrival card, and should therefore carry `task:dropoff:*`, is an open design
     * question a privacy fix must not answer by accident. This is what pins that it did not.
     */
    @Test
    fun `the dropoff workflow-sheet frames recognize, carry no flow, and leave PlatformRegion untouched (#1058)`() {
        assertFlowlessAndNeutral(
            "snapshots/dropoff_workflow_sheet",
            "doordash.screen.dropoff_workflow_sheet",
        )
    }

    /**
     * #1107 — the fourth recognize-only surface, same reason again: DoorDash 8.97.8's "Drop off
     * steps" wrapper shipped the customer's free-text instruction (with a gate code in it) to
     * UNKNOWN captures, and the only control for a leaking surface is a rule that recognizes it
     * and declares a `redact`. The rule declares no `state` deliberately — the wrapper hosts the
     * photo / signature / handoff steps that `dropoff_photo` and `dropoff_handoff` already own on
     * the `drop_off_workflow_host_fragment` surface, so whether it should ALSO assert
     * `task:dropoff:arrived` is a lifecycle question a privacy fix must not answer by accident.
     * This is what pins that it did not.
     */
    @Test
    fun `the drop-off steps frames recognize, carry no flow, and leave PlatformRegion untouched (#1107)`() {
        assertFlowlessAndNeutral(
            "snapshots/dropoff_step_instructions",
            "doordash.screen.dropoff_step_instructions",
        )
    }

    /**
     * #1127 — the 8.99.20 "Can't hand order to customer" page, recognized purely so its
     * 'Contact <customer>' step title can be redacted. It is the START of a customer-unavailable
     * handoff, so whether it should mark the dropoff lifecycle is a real question — and one this
     * privacy fix must not answer by accident. This pins that it did not.
     */
    @Test
    fun `the customer-unavailable frames recognize, carry no flow, and leave PlatformRegion untouched (#1127)`() {
        assertFlowlessAndNeutral(
            "snapshots/dropoff_customer_unavailable",
            "doordash.screen.dropoff_customer_unavailable",
        )
    }

    /**
     * #1139 — the multi-order pickup picker ('Select an Order'), recognized purely so its
     * per-row 'For <customer> by <h:mm>' lines can be redacted. Same neutrality claim.
     */
    @Test
    fun `the order-picker frame recognizes, carries no flow, and leaves PlatformRegion untouched (#1139)`() {
        assertFlowlessAndNeutral(
            "snapshots/pickup_order_picker",
            "doordash.screen.pickup_order_picker",
        )
    }

    /**
     * #856 — the first UBER recognize-only surface: the Trip Radar board, recognized purely so
     * its cards' prefix-less customer cross-street dropoff lines can be redacted. The board is a
     * multi-offer surface whose offer-lifecycle meaning is #251's design; this privacy fix must
     * not answer it by accident (no flow, no modeHint, no pending offer). This pins that it did not.
     */
    @Test
    fun `the Trip Radar board frames recognize, carry no flow, and leave PlatformRegion untouched (#856)`() {
        assertFlowlessAndNeutral(
            "snapshots/trip_radar_board",
            "uber.screen.trip_radar_board",
        )
    }

    /**
     * #1726 — Uber's Trip Details page and Earnings Activity feed, recognized so their captures mask the drop-off
     * street and the map's coordinates. Trip Details shows a trip's real pay, and placing it on a delivery is #1726's
     * second step; these pin that recognizing the pages placed nothing.
     */
    @Test
    fun `the Uber Trip Details frames recognize, carry no flow, and leave PlatformRegion untouched (#1726)`() {
        assertFlowlessAndNeutral("snapshots/trip_details", "uber.screen.trip_details")
    }

    @Test
    fun `the Uber Activity Feed frames recognize, carry no flow, and leave PlatformRegion untouched (#1726)`() {
        assertFlowlessAndNeutral("snapshots/activity_feed", "uber.screen.activity_feed")
    }

    /**
     * #1079 — two more recognize-only surfaces from DoorDash 8.95.6: the alcohol-flow warning
     * sheet and the mid-render going-to-store sheet (the latter recognized so its `Delivery for`
     * customer row is masked by a rule rather than only by the UNKNOWN-path backstop). Whether
     * either should assert a `task:*` flow is a lifecycle question this privacy fix must not
     * answer by accident; these pin that it did not.
     */
    @Test
    fun `the alcohol warning-sheet frames recognize, carry no flow, and leave PlatformRegion untouched (#1079)`() {
        assertFlowlessAndNeutral(
            "snapshots/dropoff_alcohol_warning_sheet",
            "doordash.screen.dropoff_alcohol_warning_sheet",
        )
    }

    @Test
    fun `the going-to-store sheet frames recognize, carry no flow, and leave PlatformRegion untouched (#1079)`() {
        assertFlowlessAndNeutral(
            "snapshots/pickup_going_to_store_sheet",
            "doordash.screen.pickup_going_to_store_sheet",
        )
    }

    /**
     * #1730 — Instacart's seven order surfaces (debug build), recognized purely so their captures are masked. Whether
     * they should mark the order lifecycle is #1731's question; this privacy fix must not answer it by accident.
     * `InstacartOrderScreensReplayTest` pins the same inside a live shift.
     */
    @Test
    fun `the Instacart order frames recognize, carry no flow, and leave PlatformRegion untouched (#1730)`() {
        for (surface in listOf(
            "order_delivery", "order_delivery_intro", "order_gather_bags", "order_head_to_store",
            "order_chat_list", "order_chat_thread", "order_chat_camera",
        )) {
            assertFlowlessAndNeutral("snapshots/$surface", "instacart.screen.$surface")
        }
    }

    private fun assertFlowlessAndNeutral(corpus: String, expectedRuleId: String) {
        val frames = SessionReplay.loadSession(corpus)
        assertTrue("the $corpus corpus must not be empty", frames.isNotEmpty())
        val platforms = frames.map { frame ->
            requireNotNull(Platform.fromWire(frame.wire)) {
                "${frame.file}: unknown platform wire '${frame.wire}'"
            }
        }.distinct()
        require(platforms.size == 1) {
            "the $corpus corpus must contain exactly one platform, saw $platforms"
        }
        val platform = platforms.single()

        // (a) They RECOGNIZE — the rule is live, so this is not a vacuous pass over UNKNOWN frames.
        val observations = SessionReplay.replayRecognition(frames)
        assertEquals(
            "every committed frame must classify as $expectedRuleId",
            List(frames.size) { expectedRuleId },
            observations.map { it.ruleId },
        )

        // (b) They carry NO flow and NO modeHint — the "recognize-only" half of the claim.
        assertTrue(
            "a recognize-only rule must contribute no flow: ${observations.map { it.flow }}",
            observations.all { it.flow == null },
        )
        assertTrue(
            "a recognize-only rule must contribute no modeHint: ${observations.map { it.modeHint }}",
            observations.all { it.modeHint == null },
        )

        // (c) NEUTRALITY — and note what it is NOT. Folding these frames through the real state
        // machine DOES create the platform's `PlatformRegion` where none existed (default `Offline`,
        // `lastObservedAt` stamped), which is precisely why "state-inert" was the wrong word: the
        // observation reaches the machine and is accounted for. What must hold is that it carries
        // no LIFECYCLE content and moves none.
        val steps = SessionReplay.reduce(frames)
        assertEquals("every frame must produce a step", frames.size, steps.size)

        for (step in steps) {
            assertEquals(
                "${step.frame?.file}: a flow-less recognized frame must emit no events",
                emptyList<Any>(),
                step.events,
            )
            val region = step.stateAfter.regions.platforms[platform]
            requireNotNull(region) { "${step.frame?.file}: expected a ${platform.displayName} region" }
            assertEquals("${step.frame?.file}: no session", null, region.session)
            assertEquals("${step.frame?.file}: no active job", null, region.activeJob)
            assertEquals("${step.frame?.file}: no active task", null, region.activeTask)
            assertEquals("${step.frame?.file}: no retired tasks", emptyList<Any>(), region.recentTasks)
            assertEquals("${step.frame?.file}: no pending offers", emptyList<Any>(), region.pendingOffers)
            assertEquals("${step.frame?.file}: no graced commit", null, region.pendingDestructive)
            assertEquals("${step.frame?.file}: no graced mode resume", null, region.pendingModeResume)
            // The rule declares no modeHint, so the region must stay at its DEFAULT mode — a
            // recognize-only frame must never be able to assert Online/Offline (the #857/#874/#875
            // class: claiming a mode from absence forges state).
            assertEquals(
                "${step.frame?.file}: mode must stay at the default, never asserted from a " +
                    "modeHint-less frame",
                cloud.trotter.log.gig.domain.state.PlatformRegion(platform).mode,
                region.mode,
            )
        }

        // And nothing but the liveness stamp moves BETWEEN the frames: normalising
        // `lastObservedAt` (a "we saw the app" timestamp, not lifecycle) the regions are equal.
        val normalised = steps.map {
            it.stateAfter.regions.platforms[platform]!!.copy(lastObservedAt = 0L)
        }
        assertEquals(
            "consecutive $expectedRuleId frames must differ only by the liveness stamp",
            List(normalised.size) { normalised.first() },
            normalised,
        )
    }
}
