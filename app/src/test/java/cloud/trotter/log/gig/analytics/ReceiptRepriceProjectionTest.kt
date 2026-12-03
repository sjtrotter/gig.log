package cloud.trotter.log.gig.analytics

import androidx.room.Room
import cloud.trotter.log.gig.core.data.analytics.AnalyticsProjector
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.event.AppEventEntity
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.CrossPlatformRegionStepper
import cloud.trotter.log.gig.core.state.EffectMap
import cloud.trotter.log.gig.core.state.FlowRegionStepper
import cloud.trotter.log.gig.core.state.PlatformRegionStepper
import cloud.trotter.log.gig.core.state.StateMachine
import cloud.trotter.log.gig.core.state.TransitionPolicy
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import cloud.trotter.log.gig.domain.model.pay.ParsedPay
import cloud.trotter.log.gig.domain.model.pay.ParsedPayItem
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * #1084 item 5 — the receipt invariant "Σ drop pay == the receipt total", checked AFTER persistence and projection.
 *
 * The `:core:state` receipt tests read raw emissions, and a task minted twice there is read by its latest payload.
 * `app_events` keeps the FIRST: the engine writes a `LogEvent` only when its effect key has not fired. So this test
 * drives the real [StateMachine] over a receipt and resumption history (the receipt collapsed, an offer overlay over
 * it, the receipt back expanded with a changed total, then the close), writes each emission through the engine's own
 * gate (`effects_fired`, then [AppEventRepo.insertAndMark]), folds the log with the real [AnalyticsProjector], and
 * reads `delivery_records`.
 *
 * Invented store names only. A proven single offer (one accepted offer, its card showing one drop, at this store),
 * so the receipt pays the drop (#1598).
 */
@RunWith(RobolectricTestRunner::class)
class ReceiptRepriceProjectionTest {

    private lateinit var db: GigLogDatabase
    private lateinit var repo: AppEventRepo
    private lateinit var prefs: AppPreferencesRepository

    private val machine = StateMachine(
        flowStepper = FlowRegionStepper(),
        platformStepper = PlatformRegionStepper(),
        crossPlatformStepper = CrossPlatformRegionStepper(),
        transitionPolicy = TransitionPolicy(),
        effectMap = EffectMap(),
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), GigLogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = AppEventRepo(db, db.appEventDao(), db.effectsFiredDao())
        prefs = mock { on { userEconomy } doReturn flowOf(UserEconomy()) }
    }

    @After
    fun tearDown() = db.close()

    private val store = "Store A #55"

    private fun drop() = Task(
        taskId = "t1", jobId = "J1", phase = TaskPhase.DROPOFF, storeName = store, customerNameHash = "cust-t1",
        startedAt = 3_000L,
    )

    /** A live single-offer job on its arrived dropoff, about to see the receipt. */
    private fun liveDropoff() = PlatformRegion(
        platform = Platform.DoorDash,
        mode = Mode.Online,
        session = Session("S1", startedAt = 100L),
        activeJob = Job(
            "J1", offerStoreHint = listOf("Store A (Loop 410)"), parentOfferHash = "o1", startedAt = 200L,
            acceptedOffers = listOf(
                AcceptedOfferEconomics(
                    offerHash = "o1", payAmount = 9.00, storeHints = listOf("Store A (Loop 410)"),
                    cardDropoffCount = 1, acceptedAt = 100L,
                ),
            ),
            tasks = listOf(drop()),
        ),
        activeTask = drop().copy(arrivedAt = 3_500L),
        lastActedFlow = Flow.TaskDropoffArrived,
    )

    private fun receiptFrame(parsed: ParsedFields.PostTaskFields, at: Long) = Observation.Screen(
        timestamp = at, captureId = "cap-$at", ruleId = "doordash.screen.delivery_summary",
        metadata = ReplayMetadata.EMPTY, flow = Flow.PostTask, modeHint = Mode.Online, parsed = parsed,
    )

    private fun offerFrame(at: Long) = Observation.Screen(
        timestamp = at, captureId = "cap-$at", ruleId = "doordash.screen.offer_popup",
        metadata = ReplayMetadata.EMPTY, flow = Flow.OfferPresented, modeHint = Mode.Online,
        parsed = ParsedFields.OfferFields(
            parsedOffer = ParsedOffer(
                offerHash = "hash-B", payAmount = 12.0, distanceMiles = 5.0,
                orders = listOf(
                    ParsedOrder(
                        orderIndex = 0, orderType = OrderType.PICKUP, storeName = "Store B",
                        itemCount = 1, isItemCountEstimated = false, badges = emptySet(),
                    ),
                ),
            ),
        ),
    )

    private fun idleFrame(at: Long) = Observation.Screen(
        timestamp = at, captureId = "cap-$at", ruleId = "doordash.screen.idle",
        metadata = ReplayMetadata.EMPTY, flow = Flow.Idle, modeHint = Mode.Online, parsed = ParsedFields.None,
    )

    private fun graceCommit(at: Long) = Observation.Timeout(
        timestamp = at, type = TimeoutType.GRACE_COMMIT, targetPlatform = Platform.DoorDash,
    )

    /** The same delivery, itemized at $20.00 — the receipt's total changed while it was off screen. */
    private val expandedPay = ParsedPay(
        appPayComponents = listOf(ParsedPayItem("Base Pay", 9.70)),
        customerTips = listOf(ParsedPayItem(store, 10.30)),
    )

    @Test
    fun `a receipt read collapsed, resumed and expanded folds to the receipt total after persistence`() = runBlocking {
        db.appEventDao().insert(
            AppEventEntity(
                aggregateId = "S1",
                eventType = AppEventType.DASH_START,
                eventPayload = AppEventCodec.encodePayload(
                    SessionStartPayload("S1", Platform.DoorDash.name, 100L, SessionStartSource.INTERACTION, "x"),
                ),
                occurredAt = 100L,
            ),
        )

        var state = AppState(
            regions = Regions(
                flow = FlowRegion(flow = Flow.TaskDropoffArrived),
                platforms = mapOf(Platform.DoorDash to liveDropoff()),
                crossPlatform = CrossPlatformRegion(),
            ),
        )
        val emitted = mutableListOf<AppEffect.LogEvent>()
        listOf(
            receiptFrame(ParsedFields.PostTaskFields(totalPay = 16.70, parsedPay = null, isExpanded = false), 10_000L),
            offerFrame(11_000L), // an unaccepted offer overlays the receipt: the exit mints off the collapsed total
            receiptFrame(
                ParsedFields.PostTaskFields(totalPay = expandedPay.total, parsedPay = expandedPay, isExpanded = true),
                13_000L,
            ), // the receipt resumes, expanded
            idleFrame(14_000L),
            graceCommit(15_501L), // past the expanded frame's retire window, in case the idle frame did not close
        ).forEach { obs ->
            val t = machine.step(state, obs)
            state = t.newState
            emitted += t.effects.filterIsInstance<AppEffect.LogEvent>()
        }

        val minted = emitted.filter { it.event.type == AppEventType.DELIVERY_COMPLETED }
        assertTrue("the history mints the drop more than once: ${minted.size}", minted.size >= 2)
        assertEquals("…under one durable key", 1, minted.map { it.effectKey }.toSet().size)

        // The engine's gate (`SideEffectEngine`): an effect key that already fired is not written again.
        val effectsFired = db.effectsFiredDao()
        emitted.forEach { e ->
            if (!effectsFired.hasBeenFired(e.effectKey)) {
                repo.insertAndMark(e.event, metadataJson = null, effectKey = e.effectKey, correlationVersion = 0L)
            }
        }
        val persisted = repo.getEventsByType(AppEventType.DELIVERY_COMPLETED).first()
        assertEquals("one completion reaches app_events", 1, persisted.size)
        val first = persisted.single().payload as DeliveryPayload
        assertNull("…the FIRST, minted off the collapsed receipt", first.parsedPay)
        assertEquals(16.70, first.totalPay!!, 1e-9)
        assertEquals(1, repo.getEventsByType(AppEventType.DELIVERY_RECEIPT_REPRICE).first().size)

        AnalyticsProjector(db, repo, db.appEventDao(), db.analyticsDao(), prefs).catchUp()

        val row = db.analyticsDao().deliveryRecordByTask("t1")
        assertNotNull(row)
        assertEquals("the re-price corrected the row", PayBasis.DROP_SHARE, row!!.payBasis)
        assertNotNull(row.receiptRepricedAt)
        val totals = db.analyticsDao().deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals("one delivery row", 1, totals.deliveries)
        assertEquals("Σ drop pay == the receipt total", expandedPay.total, totals.pay, 1e-9)
    }
}
