package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PickupActivity
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.TaskSubFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1777: an add-on offer card read for longer than the leave-grace must not retire the task under it.
 *
 * The fielded shape: an arrived, shopping pickup; an add-on card comes up and stays up past the 10 s grace; the
 * `GRACE_COMMIT` armed at the card's first frame retired (and confirmed) the pickup while the card was still on screen,
 * and the store-less shopping frame that followed minted a second "Unknown" pickup. The grace armed for a card now
 * runs from the card's last frame: each card frame moves the deadline (a new `WakeId`, so the earlier timer is inert),
 * and the lazy expiry lets a late card frame through to that move instead of committing.
 */
class OfferCardHoldsTaskRetireTest {

    private val machine = StateMachine(
        FlowRegionStepper(), PlatformRegionStepper(), CrossPlatformRegionStepper(), TransitionPolicy(), EffectMap(),
    )
    private val platform = Platform.DoorDash
    private val graceMs = TransitionPolicy().gracePeriodMs(platform)
    private val t0 = 1_000_000L

    private val pickup = Task(
        taskId = "pickup-target", jobId = "job", phase = TaskPhase.PICKUP, subPhase = TaskSubFlow.ARRIVED,
        storeName = "Target", activity = PickupActivity.SHOPPING, startedAt = 500_000L, arrivedAt = 600_000L,
    )
    private val dropoff = Task(
        taskId = "dropoff-cust", jobId = "job", phase = TaskPhase.DROPOFF, subPhase = TaskSubFlow.ARRIVED,
        customerNameHash = "cust", customerAddressHash = "cust-address", startedAt = 500_000L, arrivedAt = 600_000L,
    )

    private fun initial(active: Task, flow: Flow) = AppState(
        regions = Regions(
            flow = FlowRegion(flow = flow, activePlatform = platform),
            platforms = mapOf(
                platform to PlatformRegion(
                    platform = platform, mode = Mode.Online, session = Session("dash", startedAt = 0L),
                    activeJob = Job(
                        "job", offerStoreHint = listOf("Target"), parentOfferHash = null,
                        startedAt = 400_000L, tasks = listOf(active),
                    ),
                    activeTask = active,
                    lastActedFlow = flow,
                ),
            ),
        ),
    )

    private fun screen(at: Long, flow: Flow, parsed: ParsedFields) = Observation.Screen(
        timestamp = at, captureId = null, ruleId = "doordash.screen.synthetic", metadata = ReplayMetadata.EMPTY,
        flow = flow, modeHint = Mode.Online, parsed = parsed,
    )

    private fun card(at: Long) = screen(at, Flow.OfferPresented, ParsedFields.None)
    private fun idle(at: Long) = screen(at, Flow.Idle, ParsedFields.IdleFields())

    /** The shopping screen names no store. */
    private fun shopping(at: Long) = screen(
        at, Flow.TaskPickupArrived,
        ParsedFields.TaskFields(
            activity = PickupActivity.SHOPPING, phase = TaskPhase.PICKUP, subFlow = TaskSubFlow.ARRIVED, storeName = null,
        ),
    )

    private fun dropoffArrived(at: Long) = screen(
        at, Flow.TaskDropoffArrived,
        ParsedFields.TaskFields(
            phase = TaskPhase.DROPOFF, subFlow = TaskSubFlow.ARRIVED,
            customerNameHash = "cust", customerAddressHash = "cust-address",
        ),
    )

    private fun wake(at: Long, wakeId: Long) = Observation.Timeout(
        timestamp = at, type = TimeoutType.GRACE_COMMIT, targetPlatform = platform,
        payload = ObservationPayload.GraceWake(wakeId),
    )

    /** Steps [obs] in order, collecting every logged event type. */
    private class Run(var state: AppState, private val machine: StateMachine) {
        val events = mutableListOf<AppEventType>()
        val region get() = state.regions.platforms.getValue(Platform.DoorDash)
        fun step(obs: Observation) {
            val t = machine.step(state, obs)
            events += t.effects.filterIsInstance<AppEffect.LogEvent>().map { it.event.type }
            state = t.newState
        }
        fun retireWakeId() = requireNotNull(region.pendingDestructive).also {
            assertEquals(DestructiveKind.TASK_RETIRE, it.kind)
        }.wakeId.value
    }

    /**
     * Card frames at t0, +5 s, +12 s, +16 s with each superseded timer firing on time in between, then the store-less
     * shopping frame: one pickup, still open, never confirmed.
     */
    private fun cardOverTask(active: Task, flow: Flow): Run {
        val run = Run(initial(active, flow), machine)
        run.step(card(t0))
        val armed = requireNotNull(run.region.pendingDestructive)
        assertEquals(Flow.OfferPresented, armed.armedFromFlow)
        assertEquals(t0 + graceMs, armed.deadline)
        val firstWake = armed.wakeId.value

        run.step(card(t0 + 5_000L))
        val secondWake = run.retireWakeId()
        assertNotEquals("a moved deadline is a new timer identity", firstWake, secondWake)
        assertEquals(t0 + 5_000L + graceMs, run.region.pendingDestructive!!.deadline)
        assertEquals("since keeps the leave time", t0, run.region.pendingDestructive!!.since)

        run.step(wake(t0 + graceMs + 3L, firstWake))
        assertEquals("the first timer is inert", active.taskId, run.region.activeTask?.taskId)

        run.step(card(t0 + 12_000L))
        run.step(wake(t0 + 5_000L + graceMs + 3L, secondWake))
        val thirdWake = run.retireWakeId()
        run.step(card(t0 + 16_000L))
        run.step(wake(t0 + 12_000L + graceMs + 3L, thirdWake))

        assertEquals("the task under the card is still active", active.taskId, run.region.activeTask?.taskId)
        assertNull(run.region.activeTask?.completedAt)
        assertEquals(t0 + 16_000L + graceMs, run.region.pendingDestructive?.deadline)
        assertEquals(t0, run.region.pendingDestructive?.since)
        return run
    }

    @Test
    fun `a card read past the grace keeps the pickup open, and the store-less shopping frame resumes it`() {
        val run = cardOverTask(pickup, Flow.TaskPickupArrived)
        run.step(shopping(t0 + 23_000L))

        val task = requireNotNull(run.region.activeTask)
        assertEquals(pickup.taskId, task.taskId)
        assertEquals("Target", task.storeName)
        assertEquals(pickup.arrivedAt, task.arrivedAt)
        assertNull(task.completedAt)
        assertNull(task.confirmedAt)
        assertNull("the shopping frame cancels the grace", run.region.pendingDestructive)
        assertEquals(
            "no second pickup",
            listOf(pickup.taskId),
            (run.region.activeJob!!.tasks + run.region.recentTasks).filter { it.phase == TaskPhase.PICKUP }
                .map { it.taskId }.distinct(),
        )
        assertTrue(run.region.recentTasks.none { it.taskId == pickup.taskId })
        assertTrue("nothing confirmed the pickup", AppEventType.PICKUP_CONFIRMED !in run.events)
    }

    @Test
    fun `a card read past the grace keeps an active dropoff open`() {
        val run = cardOverTask(dropoff, Flow.TaskDropoffArrived)
        run.step(dropoffArrived(t0 + 23_000L))

        val task = requireNotNull(run.region.activeTask)
        assertEquals(dropoff.taskId, task.taskId)
        assertNull(task.completedAt)
        assertNull(run.region.pendingDestructive)
        assertTrue(run.region.recentTasks.none { it.taskId == dropoff.taskId })
        assertTrue(AppEventType.DELIVERY_COMPLETED !in run.events)
        assertTrue(AppEventType.DELIVERY_CONFIRMED !in run.events)
    }

    @Test
    fun `a card frame arriving after the deadline extends the retire instead of committing it`() {
        // The lazy expiry runs before the task lifecycle; the card frame must reach the extension.
        val run = Run(initial(pickup, Flow.TaskPickupArrived), machine)
        run.step(card(t0))
        val firstWake = run.retireWakeId()
        run.step(card(t0 + graceMs + 2_000L))

        assertEquals(pickup.taskId, run.region.activeTask?.taskId)
        val pending = requireNotNull(run.region.pendingDestructive)
        assertEquals(t0 + graceMs + 2_000L + graceMs, pending.deadline)
        assertEquals(t0, pending.since)
        assertNotEquals(firstWake, pending.wakeId.value)
    }

    @Test
    fun `a card frame after a clock rollback still supersedes the first timer`() {
        val run = Run(initial(pickup, Flow.TaskPickupArrived), machine)
        run.step(card(t0))
        val firstWake = run.retireWakeId()
        run.step(card(t0 - 20_000L))
        val pending = requireNotNull(run.region.pendingDestructive)
        assertEquals(t0 - 20_000L + graceMs, pending.deadline)
        assertNotEquals("the moved deadline is a new timer identity", firstWake, pending.wakeId.value)

        run.step(wake(t0 - 15_000L, firstWake))
        assertEquals("the superseded timer is inert", pickup.taskId, run.region.activeTask?.taskId)
    }

    @Test
    fun `a card that leaves to a sustained idle still retires the task at the leave time`() {
        val run = Run(initial(pickup, Flow.TaskPickupArrived), machine)
        run.step(card(t0))
        run.step(card(t0 + 5_000L))
        run.step(idle(t0 + 8_000L))
        val pending = requireNotNull(run.region.pendingDestructive)
        assertEquals("an idle frame does not move the card's grace", t0 + 5_000L + graceMs, pending.deadline)
        assertEquals(Flow.OfferPresented, pending.armedFromFlow)
        assertNotNull(run.region.activeTask)

        run.step(idle(t0 + 5_000L + graceMs + 1L))

        assertNull("the task retires once the idle outlasts the grace", run.region.activeTask)
        assertNull(run.region.pendingDestructive)
        val retired = run.region.recentTasks.single { it.taskId == pickup.taskId }
        assertEquals("completed at the honest leave time", t0, retired.completedAt)
        assertNotNull("an offer-armed retire leaves the job open (#596)", run.region.activeJob)
    }
}
