package cloud.trotter.log.gig.replay

import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.EffectMap
import cloud.trotter.log.gig.core.state.model.StepDecisions
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.AcceptedOfferEconomics
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.CrossPlatformRegion
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.test.util.E2ESessionReplay
import cloud.trotter.log.gig.test.util.ReplayApplication
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #1490, through the real emitter, engine, Room and projector: a $12 two-drop job whose first drop left a pay-less
 * receipt mid-stack. That exit mints the drop unpriced under its permanent completion key; the close's copy of it is
 * deduped by the engine, and the close's `JOB_OFFER_PAY_ATTRIBUTED` prices it, so the job records $6 + $6.
 *
 * The two steps' regions are built by hand (the `OfferPayFallbackEffectMapTest` FIX1 and close-out shapes): an
 * identity-resolved, undelivered sibling is what holds the exit non-final. Synthetic ids and quote, no field text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ReplayApplication::class)
class PaylessStackCloseE2ETest {

    private val platform = Platform.DoorDash
    private val effectMap = EffectMap()

    private fun drop(id: String, customer: String, completedAt: Long?) = Task(
        taskId = id, jobId = JOB, phase = TaskPhase.DROPOFF, storeName = "Store A",
        customerNameHash = customer, startedAt = EPOCH, completedAt = completedAt,
    )

    private fun job(tasks: List<Task>) = Job(
        jobId = JOB, offerStoreHint = emptyList(), parentOfferHash = null,
        acceptedOffers = listOf(AcceptedOfferEconomics(offerHash = "offer-a", payAmount = 12.0, acceptedAt = EPOCH)),
        tasks = tasks, startedAt = EPOCH,
    )

    private fun region(job: Job?, active: Task? = null, recent: List<Task> = emptyList()) = PlatformRegion(
        platform = platform, mode = Mode.Online, session = Session(SID, startedAt = EPOCH),
        activeJob = job, activeTask = active, recentTasks = recent,
    )

    private fun state(flow: Flow, region: PlatformRegion) = AppState(
        regions = Regions(flow = FlowRegion(flow = flow), platforms = mapOf(platform to region), crossPlatform = CrossPlatformRegion()),
    )

    private fun idle(at: Long) = Observation.Screen(
        timestamp = at, captureId = null, ruleId = "${platform.wire}.screen.synthetic",
        metadata = ReplayMetadata.EMPTY, flow = Flow.Idle, modeHint = null, parsed = ParsedFields.None,
    )

    private fun E2ESessionReplay.write(events: List<AppEffect.LogEvent>) {
        events.forEach { executor.process(it) }
        drain()
    }

    private fun logged(prev: AppState, next: AppState, at: Long): List<AppEffect.LogEvent> =
        effectMap.diff(prev, next, idle(at), StepDecisions.NONE).filterIsInstance<AppEffect.LogEvent>()

    private fun E2ESessionReplay.deliveries() = rows("SELECT * FROM delivery_records ORDER BY eventSequenceId")

    private fun cents(row: Map<String, String?>) = row["realizedPay"]?.let { Math.round(it.toDouble() * 100) }

    @Test
    fun `PaylessStackClosePricesInlineNoneOnce - the job ends at 6 plus 6, one completion per drop`() {
        val app = RuntimeEnvironment.getApplication() as ReplayApplication
        val replay = E2ESessionReplay(app, EPOCH)
        try {
            replay.start()
            replay.write(listOf(AppEffect.LogEvent(
                AppEvent(AppEventType.DASH_START, EPOCH, SID, SessionStartPayload(SID, platform.name, EPOCH, SessionStartSource.INTERACTION, "x")),
                effectKeyOverride = "log:DASH_START:$SID",
            )))

            // The mid-stack exit: d1 leaves its pay-less receipt while d2 is resolved and undelivered.
            val open = region(job(listOf(drop("d1", "cust-1", null), drop("d2", "cust-2", null))), active = drop("d1", "cust-1", null))
            replay.write(logged(state(Flow.PostTask, open), state(Flow.Idle, open), EPOCH + 1_000L))
            assertEquals("d1 minted unpriced", listOf(PayBasis.NONE), replay.deliveries().map { it["payBasis"] })

            // The close: both drops delivered, the job gone.
            val done = listOf(drop("d1", "cust-1", EPOCH + 1_000L), drop("d2", "cust-2", EPOCH + 2_000L))
            val closing = region(job(done), recent = done)
            val close = logged(state(Flow.Idle, closing), state(Flow.Idle, closing.copy(activeJob = null)), EPOCH + 3_000L)
            val (attribution, completions) = close.partition { it.event.type == AppEventType.JOB_OFFER_PAY_ATTRIBUTED }
            assertEquals("the close re-emits d1 and mints d2", listOf("d1", "d2"), completions
                .filter { it.event.type == AppEventType.DELIVERY_COMPLETED }.map { it.effectKey.substringAfterLast(':') })
            replay.write(completions)
            val beforeCorrection = replay.deliveries()
            assertEquals(listOf(null, 600L), beforeCorrection.map(::cents))
            val sessionsBefore = replay.rows("SELECT deliveries FROM session_records")

            replay.write(attribution)
            val after = replay.deliveries()
            assertEquals("\$6 + \$6", listOf(600L, 600L), after.map(::cents))
            assertEquals(listOf(PayBasis.OFFER_PAY, PayBasis.OFFER_PAY), after.map { it["payBasis"] })
            assertEquals(
                "one durable completion per drop",
                listOf("DELIVERY_COMPLETED", "DELIVERY_COMPLETED"),
                replay.rows("SELECT eventType FROM app_events WHERE eventType = 'DELIVERY_COMPLETED'").map { it["eventType"] },
            )
            val unchanged = setOf("realizedPay", "payBasis", "netProfit")
            assertEquals(
                "the correction moves pay and net only: no count, mileage or time",
                beforeCorrection.map { row -> row.filterKeys { it !in unchanged } },
                after.map { row -> row.filterKeys { it !in unchanged } },
            )
            assertEquals(sessionsBefore, replay.rows("SELECT deliveries FROM session_records"))
            val headline = replay.await { replay.db.hudShiftDao().latestSession(platform.wire).first()?.recordedPay }
            assertEquals("the shift's recorded pay", 1200L, headline?.let { Math.round(it * 100) })
        } finally {
            replay.close()
        }
    }

    private companion object {
        const val EPOCH = 1_790_000_000_000L
        const val SID = "s1"
        const val JOB = "J"
    }
}
