package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.model.event.payload.OdometerReadingPayload
import cloud.trotter.log.gig.domain.model.event.payload.ExpenseLoggedPayload
import cloud.trotter.log.gig.domain.model.event.payload.FuelFillupPayload
import cloud.trotter.log.gig.domain.model.event.payload.LedgerEntryVoidedPayload
import androidx.room.Room
import cloud.trotter.log.gig.core.data.analytics.AnalyticsProjector
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.core.database.analytics.AnalyticsProjectionStateEntity
import cloud.trotter.log.gig.core.database.analytics.DeliveryRecordEntity
import cloud.trotter.log.gig.core.database.analytics.SessionReportSql.REPORT_SOURCE_SQL
import cloud.trotter.log.gig.core.database.analytics.SessionReportSql.SESSION_DELIVERY_JOIN_SQL
import cloud.trotter.log.gig.core.database.event.AppEventDao
import cloud.trotter.log.gig.core.database.event.AppEventEntity
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.acceptedOffer
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.evaluation
import cloud.trotter.log.gig.domain.analytics.AnalyticsPeriod
import cloud.trotter.log.gig.domain.analytics.LegState
import cloud.trotter.log.gig.domain.analytics.LegStateCodec
import cloud.trotter.log.gig.domain.analytics.MilesBasis
import cloud.trotter.log.gig.domain.analytics.ReportSource
import cloud.trotter.log.gig.domain.analytics.SessionReportRule
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryAdjustmentPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryReceiptRepricePayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliverySessionAssignPayload
import cloud.trotter.log.gig.domain.model.event.payload.ManualDeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.PayAdjustmentPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionReportCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionReportOperation
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import cloud.trotter.log.gig.domain.evaluation.TimeConstantPair
import cloud.trotter.log.gig.domain.model.pay.ParsedPay
import cloud.trotter.log.gig.domain.model.pay.ParsedPayItem
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * #314 PR2 — the [AnalyticsProjector] orchestrator against an in-memory v9 Room DB: the watermark
 * catch-up loop, restart-correct exactly-once folding, re-run idempotency, malformed-payload
 * fail-soft, and the `projectorVersion` wipe+refold. The fold arithmetic itself is covered purely
 * in `:domain`'s `RecordFoldsTest`; this proves the durable, transactional edges.
 */
@RunWith(RobolectricTestRunner::class)
class AnalyticsProjectorTest {

    private lateinit var db: GigLogDatabase
    private lateinit var analyticsDao: AnalyticsDao
    private lateinit var eventDao: AppEventDao
    private lateinit var repo: AppEventRepo
    private lateinit var prefs: AppPreferencesRepository

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, GigLogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        analyticsDao = db.analyticsDao()
        eventDao = db.appEventDao()
        repo = AppEventRepo(db, eventDao, db.effectsFiredDao())
        prefs = mock { on { userEconomy } doReturn flowOf(UserEconomy()) }
    }

    @After
    fun tearDown() = db.close()

    private fun projector() = AnalyticsProjector(db, repo, eventDao, analyticsDao, prefs)

    // ── Seeding ─────────────────────────────────────────────────────────

    private suspend fun insert(
        type: AppEventType,
        sessionId: String?,
        at: Long,
        payload: AppEventPayload?,
        odometer: Double? = null,
    ): Long = eventDao.insert(
        AppEventEntity(
            aggregateId = sessionId,
            eventType = type,
            eventPayload = payload?.let(AppEventCodec::encodePayload) ?: "{}",
            occurredAt = at,
            metadata = odometer?.let { """{"odometer":$it}""" },
        ),
    )

    private fun eval(opCpm: Double, fuelPerMile: Double = 0.0) = evaluation(
        net = 12.0 - 3.0 * opCpm, dist = 3.0, opCpm = opCpm, fuelPerMile = fuelPerMile,
        payAmount = 12.0, dollarsPerMile = 3.0,
    )

    private suspend fun seedFullSession(
        sid: String = "S1",
        opCpm: Double = 0.25,
        fuelPerMile: Double = 0.0,
        deliveryPay: Double = 10.0,
        reportedEarnings: Double = 10.0,
    ): Long {
        insert(
            AppEventType.DASH_START, sid, 1_000,
            SessionStartPayload(sid, Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, sid, 2_000,
            acceptedOffer(2_000, eval(opCpm, fuelPerMile)),
        )
        val deliverySeq = insert(
            AppEventType.DELIVERY_COMPLETED, sid, 3_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T1", storeName = "StoreX", customerHash = "c",
                phaseStartedAt = 2_400, arrivedAt = 2_880, completedAt = 3_000, totalPay = deliveryPay,
            ),
            odometer = 105.0,
        )
        insert(
            AppEventType.DASH_STOP, sid, 4_000,
            SessionStopPayload(sid, endedAt = 4_000, source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = reportedEarnings),
            odometer = 110.0,
        )
        return deliverySeq
    }

    // ── Tests ───────────────────────────────────────────────────────────

    @Test
    fun `catchUp folds a full session into records and advances the watermark`() = runBlocking {
        seedFullSession()
        projector().catchUp()

        val totals = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals(10.0, totals.pay, 1e-9)
        assertEquals(1, totals.deliveries)
        assertEquals(1, totals.jobs)

        val s = analyticsDao.sessionRecord("S1")!!
        assertEquals("doordash", s.platform)
        assertEquals(1, s.deliveries)
        assertEquals(1, s.jobsCompleted)
        assertEquals(1, s.offersAccepted)
        assertEquals(100.0, s.startOdometer!!, 1e-9)
        assertEquals(110.0, s.lastOdometer!!, 1e-9)
        assertEquals(4_000L, s.endedAt)
        assertEquals(SessionEndSource.SUMMARY_SCREEN, s.endSource)

        val sessionMiles = analyticsDao.sessionTotals(0, Long.MAX_VALUE).first()
        assertEquals(10.0, sessionMiles.miles, 1e-9) // 110 − 100

        assertEquals(4L, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `a restart between batches folds exactly once and hydrates the frozen basis from the db`() = runBlocking {
        seedFullSession(opCpm = 0.40)

        // Batch 1: DASH_START + OFFER_ACCEPTED only (watermark → 2), then the process "dies".
        projector().processBatch(limit = 2)
        assertEquals(2L, analyticsDao.getWatermark()!!.watermarkSequenceId)

        // A brand-new projector instance (fresh in-memory state) resumes from the durable watermark.
        val resumed = projector()
        resumed.processBatch(limit = 100)
        assertNull(resumed.processBatch(limit = 100)) // fully drained

        val totals = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals("delivery folded exactly once across the restart", 1, totals.deliveries)
        assertEquals(1, analyticsDao.sessionRecord("S1")!!.deliveries)
        assertEquals(4L, analyticsDao.getWatermark()!!.watermarkSequenceId)

        // The delivery folded AFTER the restart still resolved its frozen cpm — proof the session's
        // offer basis was rehydrated from offer_records, not lost with the dead process.
        val delivery = analyticsDao.lastDeliveryInSession("S1")!!
        assertEquals("OFFER_FROZEN", delivery.costBasis)
        assertEquals(0.40, delivery.frozenCostPerMile!!, 1e-9)
    }

    /** A two-drop job: T1 receipted (DROP_SHARE), T2 receipt-less carrying an offer-pay estimate. */
    private suspend fun seedMixedReceiptJob(sid: String = "S1") {
        insert(
            AppEventType.DASH_START, sid, 1_000,
            SessionStartPayload(sid, Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, sid, 2_000,
            acceptedOffer(2_000, eval(0.25)),
        )
        // T1 (seq 3): a receipt-derived share → marks jobId J1 receipted.
        insert(
            AppEventType.DELIVERY_COMPLETED, sid, 3_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T1", storeName = "StoreX", customerHash = "c1",
                phaseStartedAt = 2_400, completedAt = 3_000, dropRealizedPay = 6.0,
            ),
            odometer = 104.0,
        )
        // T2 (seq 4): a receipt-less sibling carrying an offer-pay estimate. The mixed-receipt guard
        // must DENY it (job already receipted) → NONE — even though a batch boundary splits it from T1.
        insert(
            AppEventType.DELIVERY_COMPLETED, sid, 3_500,
            DeliveryPayload(
                jobId = "J1", taskId = "T2", storeName = "StoreX", customerHash = "c2",
                phaseStartedAt = 3_100, completedAt = 3_500, offerPayShare = 6.48,
            ),
            odometer = 106.0,
        )
    }

    @Test
    fun `receiptedJobIds hydrates across a batch boundary — live order == from-zero refold (#691)`() = runBlocking {
        seedMixedReceiptJob()

        // Batch 1 stops after T1 (watermark → 3); T2 is left for a fresh projector to resume.
        projector().processBatch(limit = 3)
        assertEquals(3L, analyticsDao.getWatermark()!!.watermarkSequenceId)

        // The resumed projector has empty in-memory state — it must SELECT the receipted jobId back
        // out of delivery_records to keep the guard armed across the boundary.
        val resumed = projector()
        resumed.processBatch(limit = 100)
        assertNull(resumed.processBatch(limit = 100))

        val liveT2 = analyticsDao.deliveryRecord(4)!!
        assertEquals("guard survives the boundary → the sibling gets no estimate", "NONE", liveT2.payBasis)
        assertNull(liveT2.realizedPay)

        // From-zero refold (one drain, no boundary) must reproduce the SAME row — proof the live path
        // is rebuild-faithful. A broken hydration would make liveT2 OFFER_PAY (6.48) here but NONE below.
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 4, projectorVersion = 99))
        projector().catchUp()
        val refoldT2 = analyticsDao.deliveryRecord(4)!!
        assertEquals("live order == from-zero refold", liveT2.payBasis, refoldT2.payBasis)
        assertEquals(liveT2.realizedPay, refoldT2.realizedPay)
    }

    @Test
    fun `re-running a drained log rewrites identical tables`() = runBlocking {
        seedFullSession()
        projector().catchUp()
        val firstPay = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        val firstWatermark = analyticsDao.getWatermark()!!.watermarkSequenceId

        // Nothing new in the log — a second catch-up is a no-op rewrite.
        val stats = projector().catchUp()
        assertEquals(0, stats.events)
        val secondPay = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals(firstPay, secondPay)
        assertEquals(firstWatermark, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `a malformed payload row is skipped and counted while the rest of the batch folds`() = runBlocking {
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 0.0,
        )
        // A DELIVERY_COMPLETED whose payload never decoded (empty "{}") — must be skipped, not crash.
        insert(AppEventType.DELIVERY_COMPLETED, "S1", 2_000, payload = null, odometer = 2.0)
        insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 3_000,
            DeliveryPayload(jobId = "J1", taskId = "T1", storeName = "StoreX", phaseStartedAt = 2_400, totalPay = 7.0),
            odometer = 5.0,
        )

        projector().catchUp()

        val totals = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals("only the valid delivery is recorded", 1, totals.deliveries)
        assertEquals(7.0, totals.pay, 1e-9)
        // The watermark still advances past the skipped row — the loop can't stall.
        assertEquals(3L, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `a projectorVersion mismatch wipes and refolds to the same tables as a fresh fold`() = runBlocking {
        seedFullSession()
        projector().catchUp()
        val fresh = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()

        // Simulate a stale projection from a different fold version, plus a bogus row that a fresh
        // fold would never produce.
        analyticsDao.upsertDelivery(
            DeliveryRecordEntity(
                eventSequenceId = 9_999, sessionId = "GHOST", platform = "doordash", jobId = "JX", taskId = "TX",
                storeName = null, customerHash = null, addressHash = null, phaseStartedAt = 0, arrivedAt = null,
                completedAt = 5_000, deadlineMillis = null, realizedPay = 999.0, payBasis = "NONE",
                tip = null, basePay = null, odometerAtCompletion = null, realizedMiles = null, realizedMinutes = null,
                frozenCostPerMile = null, netProfit = null, costBasis = "NONE",
            ),
        )
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 4, projectorVersion = 99))

        projector().catchUp() // detects 99 ≠ current version → wipe + refold

        val rebuilt = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals("rebuild == fresh fold (the bogus row is gone)", fresh, rebuilt)
        assertNotNull(analyticsDao.sessionRecord("S1"))
        assertNull("the ghost session was wiped", analyticsDao.sessionRecord("GHOST"))
    }

    @Test
    fun `a fresh DASH_START infers the close of a crash-orphaned prior session`() = runBlocking {
        // Session A never gets a DASH_STOP (crash); session B starts later on the same platform.
        insert(
            AppEventType.DASH_START, "A", 1_000,
            SessionStartPayload("A", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 10.0,
        )
        insert(
            AppEventType.DELIVERY_COMPLETED, "A", 2_000,
            DeliveryPayload(jobId = "J1", taskId = "T1", storeName = "S", phaseStartedAt = 1_500, totalPay = 5.0),
            odometer = 14.0,
        )
        insert(
            AppEventType.DASH_START, "B", 9_000,
            SessionStartPayload("B", Platform.DoorDash.name, 9_000, SessionStartSource.INTERACTION, "x"),
            odometer = 20.0,
        )

        projector().catchUp()

        val a = analyticsDao.sessionRecord("A")!!
        assertEquals("orphaned session A is inferred-closed", "inferred", a.endSource)
        assertEquals("A's endedAt is its last event", 2_000L, a.endedAt)
        assertNull("the live session B stays open", analyticsDao.sessionRecord("B")!!.endedAt)
    }

    @Test
    fun `a placeholder session folded before DASH_START in an earlier batch is upgraded, not left _unknown (F1)`() = runBlocking {
        // A session-scoped event (OFFER_ACCEPTED) ordered just ahead of DASH_START — the live steady
        // state, where each app_events insert wakes a 1-event drain, so the two same-timestamp rows
        // routinely land in SEPARATE batches (also: app killed between them).
        insert(
            AppEventType.OFFER_ACCEPTED, "S1", 1_000,
            acceptedOffer(1_000, eval(0.30)),
        )
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )

        // Batch 1 folds the offer → persists an `_unknown` placeholder session_record.
        projector().processBatch(limit = 1)
        assertEquals("the offer-before-DASH_START synthesized an _unknown placeholder", "_unknown", analyticsDao.sessionRecord("S1")!!.platform)

        // Batch 2 is a FRESH projector instance → it HYDRATES the placeholder from the DB (the F1
        // locus). Against the old `started = true` hydration this took the RECOVERY non-clobber arm
        // and the session stayed `_unknown` forever; the fix upgrades it with the real platform +
        // startedAt (a still-`_unknown` hydrated row is NOT "started").
        projector().processBatch(limit = 1)

        val s = analyticsDao.sessionRecord("S1")!!
        assertEquals("DASH_START in a later batch upgrades the placeholder platform", "doordash", s.platform)
        assertEquals("and adopts the real startedAt", 1_000L, s.startedAt)
        assertEquals("and the real start odometer", 100.0, s.startOdometer!!, 1e-9)
    }

    @Test
    fun `inferred-close of a crash-orphaned session works across a batch boundary via the openSessions DB arm (F6)`() = runBlocking {
        // Session A never gets a DASH_STOP (crash); it is fully folded in batch 1 by a projector
        // instance that is then discarded, so A's context survives only in the DB.
        insert(
            AppEventType.DASH_START, "A", 1_000,
            SessionStartPayload("A", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 10.0,
        )
        insert(
            AppEventType.DELIVERY_COMPLETED, "A", 2_000,
            DeliveryPayload(jobId = "J1", taskId = "T1", storeName = "S", phaseStartedAt = 1_500, totalPay = 5.0),
            odometer = 14.0,
        )
        projector().processBatch(limit = 2)

        // Session B's DASH_START lands in a LATER batch — A is only in the DB, so the inferred-close
        // must find it via `openSessions` (the DB-row arm), not an in-memory context.
        insert(
            AppEventType.DASH_START, "B", 9_000,
            SessionStartPayload("B", Platform.DoorDash.name, 9_000, SessionStartSource.INTERACTION, "x"),
            odometer = 20.0,
        )
        projector().processBatch(limit = 100)

        val a = analyticsDao.sessionRecord("A")!!
        assertEquals("orphaned session A is inferred-closed across the batch boundary", "inferred", a.endSource)
        assertEquals("A's endedAt is its last event", 2_000L, a.endedAt)
        assertNull("the live session B stays open", analyticsDao.sessionRecord("B")!!.endedAt)
    }

    @Test
    fun `a DataStore read failure degrades cpm to null instead of crashing the batch (retro finding 3)`() = runBlocking {
        // The economy DataStore throws (transient IO) — currentCostPerMile must catch it, log, and
        // fall back to null (never crash the drain loop or the batch transaction).
        val failingPrefs = mock<AppPreferencesRepository> {
            on { userEconomy } doReturn flow { throw RuntimeException("datastore boom") }
        }
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 0.0,
        )
        // No preceding offer in this session, so the delivery has no OFFER_FROZEN basis and would
        // normally fall back to the live economy's cpm.
        insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 2_000,
            DeliveryPayload(jobId = "J1", taskId = "T1", storeName = "StoreX", phaseStartedAt = 1_500, totalPay = 5.0),
            odometer = 4.0,
        )

        val projector = AnalyticsProjector(db, repo, eventDao, analyticsDao, failingPrefs)
        projector.catchUp() // must not throw

        val delivery = analyticsDao.lastDeliveryInSession("S1")!!
        assertEquals(
            "no offer basis + a failed cpm read → NONE, never a stale/wrong cpm",
            "NONE", delivery.costBasis,
        )
        assertNull(delivery.frozenCostPerMile)
        assertNull(delivery.netProfit)
    }

    @Test
    fun `folds the frozen fuel and non-fuel split onto delivery records and into the period sums (#659)`() = runBlocking {
        // opCpm 0.25 split fuel 0.10 / non-fuel 0.15 per mile; the delivery ran 5 miles (100→105).
        seedFullSession(opCpm = 0.25, fuelPerMile = 0.10)
        projector().catchUp()

        val d = analyticsDao.lastDeliveryInSession("S1")!!
        assertEquals(0.10, d.frozenFuelPerMile!!, 1e-9)
        assertEquals(0.15, d.frozenNonFuelPerMile!!, 1e-9)
        // Invariant: fuel + non-fuel ≈ frozenCostPerMile.
        assertEquals(d.frozenCostPerMile!!, d.frozenFuelPerMile!! + d.frozenNonFuelPerMile!!, 1e-9)

        // The offer row persisted the per-mile split (rebuild-stable hydration source).
        assertEquals(0.10, analyticsDao.lastOfferFuelPerMileInSession("S1")!!, 1e-9)
        assertEquals(0.15, analyticsDao.lastOfferNonFuelPerMileInSession("S1")!!, 1e-9)

        // Period sums = Σ perMile × realizedMiles (5 mi): fuel 0.50, non-fuel 0.75.
        val totals = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals(0.50, totals.fuelCost!!, 1e-9)
        assertEquals(0.75, totals.nonFuelCost!!, 1e-9)
    }

    @Test
    fun `no-offer session leaves the frozen split null and the period sums null (3-step fallback, #659)`() = runBlocking {
        // A delivery with no preceding offer → CURRENT_FALLBACK cpm, no split. The period fuel/non-fuel
        // SUMs are NULL (no split coverage), the signal the waterfall uses to fall back to 3-step.
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 0.0,
        )
        insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 2_000,
            DeliveryPayload(jobId = "J1", taskId = "T1", storeName = "StoreX", phaseStartedAt = 1_500, totalPay = 5.0),
            odometer = 4.0,
        )
        projector().catchUp()

        val d = analyticsDao.lastDeliveryInSession("S1")!!
        assertEquals("CURRENT_FALLBACK", d.costBasis)
        assertNull(d.frozenFuelPerMile)
        assertNull(d.frozenNonFuelPerMile)

        val totals = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertNull("no frozen split coverage → null fuel sum", totals.fuelCost)
        assertNull(totals.nonFuelCost)
    }

    @Test
    fun `startSource persists and hydration derives started from it, not from a real platform (retro finding 2)`() = runBlocking {
        // The retro-2 hazard: a DASH_STOP carrying the real platform stamp (#314) arrives BEFORE its
        // DASH_START, in an earlier batch. It synthesizes a real-platform placeholder with startedAt =
        // the STOP time and startSource = null. Under the old `started = platform != Unknown` hydration
        // that rehydrated as started=true → the DASH_START took the RECOVERY non-clobber arm and the
        // wrong near-zero-duration startedAt stuck. With startSource-based hydration it rehydrates as
        // started=false and the DASH_START correctly upgrades startedAt.
        insert(
            AppEventType.DASH_STOP, "S1", 5_000,
            SessionStopPayload(
                "S1", endedAt = 5_000, source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = 10.0,
                platform = Platform.DoorDash.name,
            ),
            odometer = 20.0,
        )
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 10.0,
        )

        // Batch 1 folds the DASH_STOP → persists a real-platform placeholder with startSource = null.
        projector().processBatch(limit = 1)
        val afterStop = analyticsDao.sessionRecord("S1")!!
        assertEquals("doordash", afterStop.platform)
        assertNull("DASH_STOP does not stamp startSource", afterStop.startSource)
        assertEquals("placeholder startedAt is the stop time", 5_000L, afterStop.startedAt)

        // Batch 2 (fresh projector) HYDRATES the placeholder and folds the DASH_START.
        projector().processBatch(limit = 1)
        val s = analyticsDao.sessionRecord("S1")!!
        assertEquals("the real DASH_START upgraded startedAt (not stuck at the stop time)", 1_000L, s.startedAt)
        assertEquals("interaction", s.startSource)
        assertEquals(10.0, s.startOdometer!!, 1e-9)
    }

    // ── User corrections (#650) ─────────────────────────────────────────

    /** A session with a real DASH_START, one accepted offer (frozen cpm 0.25), one delivery, a stop. */
    private suspend fun seedCorrectableSession(
        sid: String = "S1",
        deliveryPay: Double = 10.0,
        reportedEarnings: Double = 20.0,
    ): Long = seedFullSession(sid = sid, deliveryPay = deliveryPay, reportedEarnings = reportedEarnings)

    @Test
    fun `a MANUAL_DELIVERY for a session with no prior rows lands its delivery AND a session row in one drain (the #661 invariant)`() = runBlocking {
        // No DASH_START at all — the correction is the only event for session "MISSED".
        insert(
            AppEventType.MANUAL_DELIVERY, "MISSED", 5_000,
            ManualDeliveryPayload(
                sessionId = "MISSED", storeName = "Chipotle", pay = 9.0, tip = 2.0,
                completedAt = 5_000, miles = 3.0, note = "app crashed before capture",
            ),
        )

        projector().catchUp()

        val totals = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals("the manual delivery is recorded", 1, totals.deliveries)
        assertEquals(9.0, totals.pay, 1e-9)

        // #661: a correction can never create a dangling-sessionId delivery row — the projector
        // synthesized + upserted the session context in the SAME transaction.
        val s = analyticsDao.sessionRecord("MISSED")
        assertNotNull("the synthesized session row landed in the same drain", s)
        assertEquals(1, s!!.deliveries)

        val d = analyticsDao.lastDeliveryInSession("MISSED")!!
        assertEquals("MANUAL", d.payBasis)
        assertEquals("Chipotle", d.storeName)
        assertEquals(3.0, d.realizedMiles!!, 1e-9)
        assertNull("a manual row has no captured customer identity", d.customerHash)
    }

    @Test
    fun `a PAY_ADJUSTMENT re-prices its target to USER_CORRECTED and shrinks the session unattributed pay`() = runBlocking {
        val deliverySeq = seedCorrectableSession(deliveryPay = 10.0, reportedEarnings = 20.0)
        projector().catchUp()

        val repo = AnalyticsRepository(analyticsDao, eventDao, db.hudShiftDao())
        assertEquals("before: reported 20 − captured 10", 10.0, repo.sessionDetail("S1").first()!!.unattributedPay, 1e-9)

        // The driver re-prices the captured delivery up to $15 (a mis-captured tip).
        insert(
            AppEventType.PAY_ADJUSTMENT, "S1", 6_000,
            PayAdjustmentPayload(targetEventSequenceId = deliverySeq, sessionId = "S1", newPay = 15.0, note = "missed tip"),
        )
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(deliverySeq)!!
        assertEquals("USER_CORRECTED", d.payBasis)
        assertEquals(15.0, d.realizedPay!!, 1e-9)
        // Net recomputed against the row's OWN frozen cpm (0.25) over its 5 realized miles.
        assertEquals(15.0 - 5.0 * 0.25, d.netProfit!!, 1e-9)
        assertEquals("frozen cpm is untouched by the re-price", 0.25, d.frozenCostPerMile!!, 1e-9)

        assertEquals("after: reported 20 − captured 15", 5.0, repo.sessionDetail("S1").first()!!.unattributedPay, 1e-9)
    }

    @Test
    fun `a PAY_ADJUSTMENT whose target row is missing is skipped without crashing and the watermark still advances`() = runBlocking {
        seedCorrectableSession()
        projector().catchUp()
        val before = analyticsDao.lastDeliveryInSession("S1")!!

        // Target a sequenceId that no delivery_record has.
        insert(
            AppEventType.PAY_ADJUSTMENT, "S1", 6_000,
            PayAdjustmentPayload(targetEventSequenceId = 9_999, sessionId = "S1", newPay = 99.0, note = "typo"),
        )
        projector().catchUp() // must not throw

        assertEquals("the target delivery is unchanged", before, analyticsDao.lastDeliveryInSession("S1"))
        assertEquals("the watermark advanced past the skipped correction", 5L, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `wiping and refolding from 0 reproduces byte-identical corrected rows (rebuild-faithful)`() = runBlocking {
        val deliverySeq = seedCorrectableSession(deliveryPay = 10.0, reportedEarnings = 20.0)
        // A manual delivery AND a re-price of the captured one.
        insert(
            AppEventType.MANUAL_DELIVERY, "S1", 5_000,
            ManualDeliveryPayload(
                sessionId = "S1", storeName = "Panera", pay = 7.5, tip = 1.5,
                completedAt = 5_000, miles = 2.0, note = "took an offer off-app",
            ),
        )
        insert(
            AppEventType.PAY_ADJUSTMENT, "S1", 6_000,
            PayAdjustmentPayload(targetEventSequenceId = deliverySeq, sessionId = "S1", newPay = 15.0, note = "missed tip"),
        )
        projector().catchUp()

        val deliveriesBefore = analyticsDao.deliveriesBetween(Long.MIN_VALUE, Long.MAX_VALUE)
        val sessionsBefore = analyticsDao.sessionsBetween(Long.MIN_VALUE, Long.MAX_VALUE)

        // Force a version-mismatch wipe + refold from watermark 0.
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 6, projectorVersion = 99))
        projector().catchUp()

        assertEquals(
            "the corrected delivery rows rebuild byte-identically from the log",
            deliveriesBefore, analyticsDao.deliveriesBetween(Long.MIN_VALUE, Long.MAX_VALUE),
        )
        assertEquals(sessionsBefore, analyticsDao.sessionsBetween(Long.MIN_VALUE, Long.MAX_VALUE))
    }

    // ── DELIVERY_RECEIPT_REPRICE (#1033 layer 2) ────────────────────────

    /** The fielded shape: a wholly receipt-less-looking job whose one drop folds an OFFER_PAY estimate. */
    private suspend fun seedCollapsedReceiptJob(sid: String = "S1"): Long {
        insert(
            AppEventType.DASH_START, sid, 1_000,
            SessionStartPayload(sid, Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, sid, 2_000,
            acceptedOffer(2_000, eval(0.25)),
        )
        return insert(
            AppEventType.DELIVERY_COMPLETED, sid, 3_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T1", storeName = "StoreX", customerHash = "c1",
                phaseStartedAt = 2_400, completedAt = 3_000, offerPayShare = 12.95,
            ),
            odometer = 105.0,
        )
    }

    /** A job whose completion already carried the itemization → the row folds DROP_SHARE at $16.70. */
    private suspend fun seedReceiptedJob(sid: String = "S1"): Long {
        insert(
            AppEventType.DASH_START, sid, 1_000,
            SessionStartPayload(sid, Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, sid, 2_000,
            acceptedOffer(2_000, eval(0.25)),
        )
        return insert(
            AppEventType.DELIVERY_COMPLETED, sid, 3_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T1", storeName = "StoreX", customerHash = "c1",
                phaseStartedAt = 2_400, completedAt = 3_000,
                totalPay = 16.70, parsedPay = lateReceipt, dropRealizedPay = 16.70,
            ),
            odometer = 105.0,
        )
    }

    private val lateReceipt = ParsedPay(
        appPayComponents = listOf(ParsedPayItem("Base Pay", 9.70)),
        customerTips = listOf(ParsedPayItem("StoreX", 7.00)),
    )

    private suspend fun insertReprice(
        at: Long,
        taskId: String = "T1",
        share: Double = 16.70,
        jobId: String = "J1",
        pay: ParsedPay = lateReceipt,
    ) = insert(
        AppEventType.DELIVERY_RECEIPT_REPRICE, "S1", at,
        DeliveryReceiptRepricePayload(
            jobId = jobId, taskId = taskId, totalPay = pay.total,
            parsedPay = pay, dropRealizedPay = share,
        ),
    )

    @Test
    fun `a DELIVERY_RECEIPT_REPRICE re-prices the row by (jobId, taskId) against its OWN frozen cpm (#1033)`() = runBlocking {
        val seq = seedCollapsedReceiptJob()
        projector().catchUp()
        val before = analyticsDao.deliveryRecord(seq)!!
        assertEquals("the collapsed receipt left it on the offer-pay estimate", "OFFER_PAY", before.payBasis)
        assertNull(before.receiptRepricedAt)

        insertReprice(at = 3_400)
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        assertEquals(16.70, d.realizedPay!!, 1e-9)
        assertEquals("DROP_SHARE", d.payBasis)
        assertEquals(7.00, d.tip!!, 1e-9)
        assertEquals(9.70, d.basePay!!, 1e-9)
        // Net recomputed against the row's OWN frozen cpm (0.25) over its own miles (5) — never today's economy.
        assertEquals(16.70 - 5.0 * 0.25, d.netProfit!!, 1e-9)
        assertEquals("frozen cpm untouched", 0.25, d.frozenCostPerMile!!, 1e-9)
        assertEquals("originalPayBasis preserved (#703)", "OFFER_PAY", d.originalPayBasis)
        assertEquals(3_400L, d.receiptRepricedAt)
    }

    @Test
    fun `a cash-only adjustment leaves receipt reprice open and cash outside pay and net`() = runBlocking {
        val seq = seedCollapsedReceiptJob()
        projector().catchUp()
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 3_100,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newCashTip = 6.0),
        )
        projector().catchUp()
        assertNull(analyticsDao.deliveryRecord(seq)!!.driverAdjustedAt)

        insertReprice(at = 3_400)
        projector().catchUp()
        val row = analyticsDao.deliveryRecord(seq)!!
        assertNull(row.driverAdjustedAt)
        assertEquals(3_400L, row.receiptRepricedAt)
        assertEquals("DROP_SHARE", row.payBasis)
        assertEquals(16.70, row.realizedPay!!, 1e-9)
        assertEquals(7.0, row.tip!!, 1e-9)
        assertEquals(16.70 - 5.0 * 0.25, row.netProfit!!, 1e-9)
        assertEquals(6.0, row.cashTip!!, 1e-9)

        // Version 15 stamped cash-only edits; launch must rebuild that ownership from events.
        analyticsDao.upsertDelivery(row.copy(driverAdjustedAt = 3_100))
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(
            watermarkSequenceId = analyticsDao.getWatermark()!!.watermarkSequenceId, projectorVersion = 15))
        projector().catchUp()
        assertEquals(row, analyticsDao.deliveryRecord(seq))
        assertEquals(21, analyticsDao.getWatermark()!!.projectorVersion)
    }

    @Test
    fun `a re-price whose target row does not exist is a counted skip, never a crash (#1033)`() = runBlocking {
        seedCollapsedReceiptJob()
        projector().catchUp()
        insertReprice(at = 3_400, taskId = "GHOST")
        projector().catchUp()
        // Nothing changed and the watermark still advanced past the event.
        assertEquals("OFFER_PAY", analyticsDao.deliveryRecordByTask("T1")!!.payBasis)
        assertEquals(4L, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `a re-price never re-prices a foreign job's row with the same taskId (#1033 job scoping)`() = runBlocking {
        seedCollapsedReceiptJob()
        projector().catchUp()
        insertReprice(at = 3_400, jobId = "J-OTHER")
        projector().catchUp()
        assertEquals("OFFER_PAY", analyticsDao.deliveryRecordByTask("T1")!!.payBasis)
        assertNull(analyticsDao.deliveryRecordByTask("T1")!!.receiptRepricedAt)
    }

    @Test
    fun `a LATER driver DELIVERY_ADJUSTMENT wins the pay over an earlier re-price (log order, #1033)`() = runBlocking {
        val seq = seedCollapsedReceiptJob()
        projector().catchUp()
        insertReprice(at = 3_400)
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 21.0),
        )
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        assertEquals("the driver is the higher authority on their own money", 21.0, d.realizedPay!!, 1e-9)
        assertEquals("USER_CORRECTED", d.payBasis)
        assertEquals("the machine's trail survives the driver edit", 3_400L, d.receiptRepricedAt)
        assertEquals("originalPayBasis is still the first-fold basis", "OFFER_PAY", d.originalPayBasis)
    }

    @Test
    fun `an EARLIER driver adjustment is never overwritten by a later re-price (#1033 driver-owned guard)`() = runBlocking {
        val seq = seedCollapsedReceiptJob()
        projector().catchUp()
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 3_100,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 21.0),
        )
        insertReprice(at = 3_400)
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        assertEquals(21.0, d.realizedPay!!, 1e-9)
        assertEquals(3_100L, d.driverAdjustedAt)
        assertEquals("USER_CORRECTED", d.payBasis)
        assertNull("the re-price was skipped, so no marker", d.receiptRepricedAt)
    }

    @Test
    fun `the CLOSE-time re-price of an already-itemized job projects to nothing (#1033 round 9 mirror)`() = runBlocking {
        // The stepper now decides at the job close from its cached receipt, without knowing whether
        // the mint already carried that itemization. When it did, the emitted event must land as a
        // pure no-op — this is the control for the close-time decision being free.
        val seq = seedReceiptedJob()
        projector().catchUp()
        val before = analyticsDao.deliveryRecord(seq)!!

        insertReprice(at = 3_400) // exactly what the mint already wrote
        projector().catchUp()

        assertEquals("byte-identical", before, analyticsDao.deliveryRecord(seq)!!)
        assertNull("and no correction marker for a correction that corrected nothing", analyticsDao.deliveryRecord(seq)!!.receiptRepricedAt)
    }

    @Test
    fun `a re-price that CHANGES the row still applies after a redundant one (#1033 round 8)`() = runBlocking {
        val seq = seedReceiptedJob()
        projector().catchUp()
        insertReprice(at = 3_400) // redundant → no-op
        projector().catchUp()
        assertNull(analyticsDao.deliveryRecord(seq)!!.receiptRepricedAt)

        val updated = ParsedPay(
            appPayComponents = listOf(ParsedPayItem("Base Pay", 9.70)),
            customerTips = listOf(ParsedPayItem("StoreX", 10.30)),
        )
        insertReprice(at = 3_500, share = 20.00, pay = updated)
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        assertEquals(20.00, d.realizedPay!!, 1e-9)
        assertEquals(10.30, d.tip!!, 1e-9)
        assertEquals(3_500L, d.receiptRepricedAt)
    }

    @Test
    fun `a re-price is rebuild-faithful — a from-zero refold reproduces the identical row (#1033)`() = runBlocking {
        val seq = seedCollapsedReceiptJob()
        projector().catchUp()
        insertReprice(at = 3_400)
        projector().catchUp()
        val incremental = analyticsDao.deliveryRecord(seq)!!

        // Force the PROJECTOR_VERSION wipe+refold path (rebuild ≡ backfill).
        analyticsDao.setWatermark(
            AnalyticsProjectionStateEntity(watermarkSequenceId = 0, projectorVersion = -1),
        )
        projector().catchUp()

        assertEquals(incremental, analyticsDao.deliveryRecord(seq)!!)
    }

    // ── DELIVERY_ADJUSTMENT (#688) + #703 originalPayBasis ──────────────

    @Test
    fun `pay-less cost survives miles edits and later pay correction with refold parity (#1133)`() = runBlocking {
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, "S1", 2_000,
            acceptedOffer(2_000, eval(0.25)),
        )
        val seq = insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 3_000,
            DeliveryPayload(jobId = "J1", taskId = "T1", storeName = "StoreX", phaseStartedAt = 2_400),
            odometer = 105.0,
        )
        projector().catchUp()
        val initial = analyticsDao.deliveryRecord(seq)!!
        assertNull(initial.realizedPay)
        assertEquals("NONE", initial.payBasis)
        assertEquals(-(5.0 * 0.25), initial.netProfit!!, 1e-9)

        // #1133: v11's null net is deliberately replaced by −cost when history refolds at v12.
        analyticsDao.upsertDelivery(initial.copy(netProfit = null))
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = seq, projectorVersion = 11))
        projector().catchUp()
        assertEquals(21, analyticsDao.getWatermark()!!.projectorVersion)
        assertEquals(initial, analyticsDao.deliveryRecord(seq))

        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 4_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newMiles = 8.0),
        )
        projector().catchUp()
        val milesEdited = analyticsDao.deliveryRecord(seq)!!
        assertNull(milesEdited.realizedPay)
        assertEquals("NONE", milesEdited.payBasis)
        assertEquals(-(8.0 * 0.25), milesEdited.netProfit!!, 1e-9)

        val payEditSeq = insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 5_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 15.0),
        )
        projector().catchUp()
        val paid = analyticsDao.deliveryRecord(seq)!!
        assertEquals(15.0, paid.realizedPay!!, 1e-9)
        assertEquals(8.0, paid.realizedMiles!!, 1e-9)
        assertEquals(0.25, paid.frozenCostPerMile!!, 1e-9)
        assertEquals(15.0 - 8.0 * 0.25, paid.netProfit!!, 1e-9)
        assertEquals("USER_CORRECTED", paid.payBasis)
        assertEquals("NONE", paid.originalPayBasis)

        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = payEditSeq, projectorVersion = 11))
        projector().catchUp()
        assertEquals("incremental corrections == from-zero refold", paid, analyticsDao.deliveryRecord(seq))
    }

    @Test
    fun `a DELIVERY_ADJUSTMENT applies every field by-PK and flips a machine row to USER_CORRECTED on a pay edit (#688)`() = runBlocking {
        val seq = seedCorrectableSession(deliveryPay = 10.0, reportedEarnings = 20.0)
        projector().catchUp()

        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_000,
            DeliveryAdjustmentPayload(
                targetEventSequenceId = seq, sessionId = "S1", newStoreName = "Bill Millers",
                newPay = 15.0, newTip = 4.0, newCashTip = 3.0, newMiles = 8.0, note = "edit",
            ),
        )
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        assertEquals("Bill Millers", d.storeName)
        assertEquals(15.0, d.realizedPay!!, 1e-9)
        assertEquals(4.0, d.tip!!, 1e-9)
        assertEquals(3.0, d.cashTip!!, 1e-9)
        assertEquals(8.0, d.realizedMiles!!, 1e-9)
        assertEquals("USER_CORRECTED", d.payBasis)
        // Net recomputed against the row's OWN frozen cpm (0.25) over the EDITED 8 miles.
        assertEquals(15.0 - 8.0 * 0.25, d.netProfit!!, 1e-9)
        assertEquals("frozen cpm untouched by the edit", 0.25, d.frozenCostPerMile!!, 1e-9)
        assertEquals("originalPayBasis preserved (#703)", "RECEIPT_TOTAL", d.originalPayBasis)
    }

    @Test
    fun `a store-only edit on an OFFER_PAY row keeps the basis and its disclosure (VET F1 regression)`() = runBlocking {
        // A wholly receipt-less job → T1 folds OFFER_PAY (the "est. offer pay" disclosure row).
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, "S1", 2_000,
            acceptedOffer(2_000, eval(0.25)),
        )
        val seq = insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 3_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T1", storeName = "StoreX", customerHash = "c1",
                phaseStartedAt = 2_400, completedAt = 3_000, offerPayShare = 12.95,
            ),
            odometer = 105.0,
        )
        projector().catchUp()
        val before = analyticsDao.deliveryRecord(seq)!!
        assertEquals("OFFER_PAY", before.payBasis)
        // #1273: the persisted values the removed receipt-less projector test pinned through Room.
        assertEquals(12.95, before.realizedPay!!, 1e-9)
        assertEquals("net = pay − 5mi × 0.25", 12.95 - 5.0 * 0.25, before.netProfit!!, 1e-9)

        // A store-name-only edit must NOT flip the basis (which would drop the estimate disclosure).
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newStoreName = "Bill Millers"),
        )
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        assertEquals("Bill Millers", d.storeName)
        assertEquals("basis (and the est. offer pay disclosure) survives a non-pay edit", "OFFER_PAY", d.payBasis)
        assertEquals("pay is unchanged", 12.95, d.realizedPay!!, 1e-9)
        assertEquals(before.netProfit!!, d.netProfit!!, 1e-9)
    }

    @Test
    fun `a DELIVERY_ADJUSTMENT with a missing target is skipped and the watermark still advances (#688)`() = runBlocking {
        seedCorrectableSession()
        projector().catchUp()
        val before = analyticsDao.lastDeliveryInSession("S1")!!

        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = 9_999, sessionId = "S1", newPay = 99.0),
        )
        projector().catchUp() // must not throw

        assertEquals("the target delivery is unchanged", before, analyticsDao.lastDeliveryInSession("S1"))
        assertEquals("the watermark advanced past the skipped adjustment", 5L, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `an adjustment in a later batch equals a from-zero refold and originalPayBasis is populated (#688 determinism)`() = runBlocking {
        val seq = seedCorrectableSession(deliveryPay = 10.0, reportedEarnings = 20.0)
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_000,
            DeliveryAdjustmentPayload(
                targetEventSequenceId = seq, sessionId = "S1", newStoreName = "Bill Millers",
                newPay = 15.0, newCashTip = 3.0,
            ),
        )

        // Live incremental: small batches force the adjustment into a LATER batch than its target.
        val live = projector()
        while (live.processBatch(limit = 1) != null) { /* drain one event at a time */ }
        val liveRow = analyticsDao.deliveryRecord(seq)!!
        assertEquals("Bill Millers", liveRow.storeName)
        assertEquals(15.0, liveRow.realizedPay!!, 1e-9)
        assertEquals("USER_CORRECTED", liveRow.payBasis)
        assertEquals("originalPayBasis stamped and preserved across batches (#703)", "RECEIPT_TOTAL", liveRow.originalPayBasis)

        // From-zero refold (one drain, no boundary) must reproduce a byte-identical row.
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = seq + 1, projectorVersion = 99))
        projector().catchUp()
        assertEquals("live == from-zero refold", liveRow, analyticsDao.deliveryRecord(seq))
    }

    // ── DELIVERY_SESSION_ASSIGN (#660 piece 2) ──────────────────────────

    /** An orphan "(No session)" completion — a real DELIVERY_COMPLETED whose event carried no sessionId. */
    private suspend fun insertOrphanDelivery(at: Long = 5_000, jobId: String = "ORPHAN", pay: Double = 8.0): Long =
        insert(
            AppEventType.DELIVERY_COMPLETED, sessionId = null, at = at,
            DeliveryPayload(
                jobId = jobId, taskId = "OT-$at", storeName = "Chipotle", customerHash = "co",
                phaseStartedAt = at - 600, completedAt = at, totalPay = pay,
            ),
            odometer = null,
        )

    @Test
    fun `a DELIVERY_SESSION_ASSIGN moves an orphan into its dash, bumps the counter, and touches no frozen column (#660)`() = runBlocking {
        seedCorrectableSession(sid = "S1", deliveryPay = 10.0, reportedEarnings = 20.0) // S1 ends with 1 delivery
        val orphanSeq = insertOrphanDelivery(pay = 8.0)
        projector().catchUp()

        val before = analyticsDao.deliveryRecord(orphanSeq)!!
        assertNull("the orphan starts session-less", before.sessionId)
        assertEquals(0, before.sessionAssigned)
        assertEquals("S1 has its one machine delivery before the assign", 1, analyticsDao.sessionRecord("S1")!!.deliveries)

        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "S1", 6_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = "S1", note = "was mine"),
        )
        projector().catchUp()

        val after = analyticsDao.deliveryRecord(orphanSeq)!!
        assertEquals("S1", after.sessionId)
        assertEquals("the driver-assigned marker is set", 1, after.sessionAssigned)
        assertEquals("session counter +1 (header/list agree)", 2, analyticsDao.sessionRecord("S1")!!.deliveries)
        // Frozen economics byte-identical: ONLY sessionId + the marker changed.
        assertEquals("attribution-only edit — every other column is byte-identical", before.copy(sessionId = "S1", sessionAssigned = 1), after)
        assertEquals(before.realizedPay, after.realizedPay)
        assertEquals(before.netProfit, after.netProfit)
        assertEquals(before.payBasis, after.payBasis)
        assertEquals(before.originalPayBasis, after.originalPayBasis)
        assertEquals(before.frozenCostPerMile, after.frozenCostPerMile)
        assertEquals(before.frozenFuelPerMile, after.frozenFuelPerMile)
        assertEquals(before.frozenNonFuelPerMile, after.frozenNonFuelPerMile)
        assertEquals(before.cashTip, after.cashTip)
        assertEquals(before.storeKey, after.storeKey)
    }

    @Test
    fun `assigning into a still-live session is skipped and the row is unchanged (ended-session guard, #660)`() = runBlocking {
        // A LIVE session: DASH_START with no DASH_STOP.
        insert(
            AppEventType.DASH_START, "LIVE", 1_000,
            SessionStartPayload("LIVE", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        val orphanSeq = insertOrphanDelivery(at = 2_000)
        projector().catchUp()
        val before = analyticsDao.deliveryRecord(orphanSeq)!!

        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "LIVE", 3_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = "LIVE"),
        )
        projector().catchUp() // must not throw

        assertEquals("a live target session is refused — row untouched", before, analyticsDao.deliveryRecord(orphanSeq))
        assertEquals("the watermark advanced past the skipped assign", 3L, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `assigning a missing target row is skipped without crashing (#660)`() = runBlocking {
        seedCorrectableSession(sid = "S1")
        projector().catchUp()

        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "S1", 6_000,
            DeliverySessionAssignPayload(targetEventSequenceId = 9_999, newSessionId = "S1"),
        )
        projector().catchUp() // must not throw
        assertEquals("watermark advanced past the skipped assign", 5L, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `a machine-attributed sessionful row is never moved (movable-rows-only guard, #660)`() = runBlocking {
        val machineSeq = seedCorrectableSession(sid = "S1", deliveryPay = 10.0) // its delivery is sessionful, sessionAssigned = 0
        // A second ended dash to try to move it into.
        seedCorrectableSession(sid = "S2", deliveryPay = 5.0)
        projector().catchUp()
        val before = analyticsDao.deliveryRecord(machineSeq)!!

        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "S2", 7_000,
            DeliverySessionAssignPayload(targetEventSequenceId = machineSeq, newSessionId = "S2"),
        )
        projector().catchUp() // must not throw

        assertEquals("a machine-attributed row is never re-attributed", before, analyticsDao.deliveryRecord(machineSeq))
        assertEquals("S1 still owns its one delivery", 1, analyticsDao.sessionRecord("S1")!!.deliveries)
        assertEquals("S2's counter is unmoved", 1, analyticsDao.sessionRecord("S2")!!.deliveries)
    }

    @Test
    fun `a platform-mismatched assign is skipped (platform-coherence guard, #660)`() = runBlocking {
        // An Uber ended session.
        insert(
            AppEventType.DASH_START, "U1", 1_000,
            SessionStartPayload("U1", Platform.Uber.name, 1_000, SessionStartSource.INTERACTION, "x"),
        )
        insert(
            AppEventType.DASH_STOP, "U1", 2_000,
            SessionStopPayload("U1", endedAt = 2_000, source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = 10.0),
        )
        projector().catchUp()
        // A movable (null-session) row that carries a KNOWN doordash platform — direct-seeded, since a
        // genuine orphan folds Unknown; this exercises the defensive coherence backstop.
        val row = DeliveryRecordEntity(
            eventSequenceId = 500, sessionId = null, platform = "doordash", jobId = "J", taskId = "T",
            storeName = "Wendys", customerHash = null, addressHash = null, phaseStartedAt = 1_500,
            arrivedAt = null, completedAt = 1_800, deadlineMillis = null, realizedPay = 8.0,
            payBasis = "RECEIPT_TOTAL", tip = null, basePay = null, odometerAtCompletion = null,
            realizedMiles = null, realizedMinutes = null, frozenCostPerMile = null, netProfit = null,
            costBasis = "NONE",
        )
        analyticsDao.upsertDelivery(row)

        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "U1", 3_000,
            DeliverySessionAssignPayload(targetEventSequenceId = 500, newSessionId = "U1"),
        )
        projector().catchUp() // must not throw

        assertEquals("a doordash row is not moved into an uber dash", row, analyticsDao.deliveryRecord(500))
    }

    @Test
    fun `a cash-bearing row cannot be unassigned (F3 sessionful-cash invariant, #660)`() = runBlocking {
        seedCorrectableSession(sid = "S1")
        projector().catchUp()
        // An assigned, cash-bearing row (direct-seed: sessionAssigned = 1, cashTip set, session-bound).
        val row = DeliveryRecordEntity(
            eventSequenceId = 500, sessionId = "S1", platform = "doordash", jobId = "J", taskId = "T",
            storeName = "Wendys", customerHash = null, addressHash = null, phaseStartedAt = 1_500,
            arrivedAt = null, completedAt = 1_800, deadlineMillis = null, realizedPay = 8.0,
            payBasis = "RECEIPT_TOTAL", tip = null, basePay = null, odometerAtCompletion = null,
            realizedMiles = null, realizedMinutes = null, frozenCostPerMile = null, netProfit = null,
            costBasis = "NONE", cashTip = 3.0, sessionAssigned = 1,
        )
        analyticsDao.upsertDelivery(row)

        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, null, 6_000,
            DeliverySessionAssignPayload(targetEventSequenceId = 500, newSessionId = null),
        )
        projector().catchUp() // must not throw

        assertEquals("a cash-bearing row is never unassigned back to the bucket", row, analyticsDao.deliveryRecord(500))
    }

    @Test
    fun `assign then unassign returns the row to the bucket and restores the counter (undo, #660)`() = runBlocking {
        seedCorrectableSession(sid = "S1", deliveryPay = 10.0)
        val orphanSeq = insertOrphanDelivery(pay = 8.0)
        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "S1", 6_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = "S1"),
        )
        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, null, 7_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = null),
        )
        projector().catchUp()

        val row = analyticsDao.deliveryRecord(orphanSeq)!!
        assertNull("the row is back in the (No session) bucket", row.sessionId)
        assertEquals("the marker is cleared", 0, row.sessionAssigned)
        assertEquals("S1's counter is restored (+1 then −1)", 1, analyticsDao.sessionRecord("S1")!!.deliveries)
    }

    @Test
    fun `an assign then a same-batch cash edit compose in log order (F3 sees the session, #660)`() = runBlocking {
        seedCorrectableSession(sid = "S1")
        projector().catchUp()
        val orphanSeq = insertOrphanDelivery(pay = 8.0)
        // Assign THEN a cash edit on the same row, both in ONE later batch.
        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "S1", 6_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = "S1"),
        )
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_100,
            DeliveryAdjustmentPayload(targetEventSequenceId = orphanSeq, sessionId = "S1", newCashTip = 4.0),
        )
        projector().catchUp()

        val row = analyticsDao.deliveryRecord(orphanSeq)!!
        assertEquals("S1", row.sessionId)
        assertEquals("the cash edit's F3 sessionful-check passes — assign committed first (log order)", 4.0, row.cashTip!!, 1e-9)
    }

    @Test
    fun `wiping and refolding reproduces byte-identical rows across assign, unassign, and re-assign (#660 rebuild-faithful)`() = runBlocking {
        seedCorrectableSession(sid = "S1", deliveryPay = 10.0, reportedEarnings = 20.0)
        seedCorrectableSession(sid = "S2", deliveryPay = 5.0, reportedEarnings = 9.0)
        val orphanSeq = insertOrphanDelivery(pay = 8.0)
        // assign → unassign → re-assign to a DIFFERENT dash: the ±1 counters must telescope identically.
        insert(AppEventType.DELIVERY_SESSION_ASSIGN, "S1", 6_000, DeliverySessionAssignPayload(orphanSeq, "S1"))
        insert(AppEventType.DELIVERY_SESSION_ASSIGN, null, 7_000, DeliverySessionAssignPayload(orphanSeq, null))
        insert(AppEventType.DELIVERY_SESSION_ASSIGN, "S2", 8_000, DeliverySessionAssignPayload(orphanSeq, "S2"))
        // Drain INCREMENTALLY (one event per batch, #660 review Fix 3) so each assign/unassign/re-assign
        // hydrates from committed DB state — a real batch-boundary path. The prior single-drain
        // "incremental" side was two identical from-zero folds and could not catch batch-boundary
        // divergence at all.
        val live = projector()
        while (live.processBatch(limit = 1) != null) { /* one event at a time */ }

        val deliveriesBefore = analyticsDao.deliveriesBetween(Long.MIN_VALUE, Long.MAX_VALUE)
        val sessionsBefore = analyticsDao.sessionsBetween(Long.MIN_VALUE, Long.MAX_VALUE)

        // Force a version-mismatch wipe + from-zero refold.
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 99))
        projector().catchUp()

        assertEquals(
            "assign/unassign/re-assign rebuild byte-identically from the log",
            deliveriesBefore, analyticsDao.deliveriesBetween(Long.MIN_VALUE, Long.MAX_VALUE),
        )
        assertEquals(sessionsBefore, analyticsDao.sessionsBetween(Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun `an assigned orphan stays invisible to a later-batch correction's hydration (jobsCompleted determinism, #660)`() = runBlocking {
        // #660 review Fix 1: after an orphan is categorized into ended S1, a LATER-batch correction that
        // re-hydrates S1 must NOT count the assigned orphan's (distinct) job — jobsCompleted is
        // deliveredJobIds.size, and hydrating it off the DB (which now shows the orphan session-bound)
        // would inflate it and pass-through-upsert the inflated counter, diverging from a from-zero
        // refold whose in-memory context (untouched by the assign fold) never sees the orphan. The
        // sessionAssigned=0 filter on deliveredJobIdsInSession is the fix.
        val machineSeq = seedCorrectableSession(sid = "S1", deliveryPay = 10.0, reportedEarnings = 20.0)
        val orphanSeq = insertOrphanDelivery(pay = 8.0, jobId = "ORPHAN")
        // Batch 1: fold the machine session + the orphan.
        projector().catchUp()
        assertEquals("S1 starts with exactly one machine job", 1, analyticsDao.sessionRecord("S1")!!.jobsCompleted)

        // Batch 2 (separate drain): assign the orphan into ended S1 — commits sessionId + marker + the
        // relative counter bump.
        insert(
            AppEventType.DELIVERY_SESSION_ASSIGN, "S1", 6_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = "S1"),
        )
        projector().catchUp()

        // Batch 3 (separate drain): an innocuous note-only DELIVERY_ADJUSTMENT on an S1 MACHINE row
        // re-hydrates the S1 context and pass-through-upserts it. The assigned orphan's job must stay
        // out of the hydrated deliveredJobIds.
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 7_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = machineSeq, sessionId = "S1", note = "annotated"),
        )
        projector().catchUp()

        assertEquals(
            "a later-batch correction must not count the assigned orphan's job — jobsCompleted stays 1",
            1, analyticsDao.sessionRecord("S1")!!.jobsCompleted,
        )
        // The delivery COUNTER still reflects the assigned orphan (the relative ±1 bump, not the
        // distinct-job set) — the two are maintained independently.
        assertEquals("the delivery counter still includes the assigned orphan", 2, analyticsDao.sessionRecord("S1")!!.deliveries)

        // A from-zero refold (single drain; its in-memory context never sees the orphan) must reproduce
        // byte-identical session + delivery rows — the equality that batch-boundary divergence breaks.
        val sessionsBefore = analyticsDao.sessionsBetween(Long.MIN_VALUE, Long.MAX_VALUE)
        val deliveriesBefore = analyticsDao.deliveriesBetween(Long.MIN_VALUE, Long.MAX_VALUE)
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 99))
        projector().catchUp()
        assertEquals(
            "session rows rebuild byte-identically from the log (incremental ≡ refold)",
            sessionsBefore, analyticsDao.sessionsBetween(Long.MIN_VALUE, Long.MAX_VALUE),
        )
        assertEquals(deliveriesBefore, analyticsDao.deliveriesBetween(Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun `a re-priced receipted row still denies a receipt-less sibling folded after a restart (#703 hydration COALESCE)`() = runBlocking {
        // T1 receipted (DROP_SHARE) then re-priced to USER_CORRECTED; the job's originalPayBasis stays
        // DROP_SHARE, so the #691 mixed-receipt guard must still see the job as receipted when the
        // receipt-less sibling T2 is folded by a FRESH projector (empty in-memory → DB hydration).
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, "S1", 2_000,
            acceptedOffer(2_000, eval(0.25)),
        )
        val t1 = insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 3_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T1", storeName = "StoreX", customerHash = "c1",
                phaseStartedAt = 2_400, completedAt = 3_000, dropRealizedPay = 6.0,
            ),
            odometer = 104.0,
        )
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 4_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = t1, sessionId = "S1", newPay = 7.0),
        )
        // Drain everything so far; T1 is now USER_CORRECTED (originalPayBasis DROP_SHARE).
        projector().catchUp()
        assertEquals("USER_CORRECTED", analyticsDao.deliveryRecord(t1)!!.payBasis)
        assertEquals("originalPayBasis keeps the first-fold receipt evidence", "DROP_SHARE", analyticsDao.deliveryRecord(t1)!!.originalPayBasis)

        // T2 (receipt-less sibling) arrives LATER — a fresh projector must hydrate the receipted-jobId
        // set from the DB via COALESCE(originalPayBasis, payBasis) and DENY the offer-pay estimate.
        insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 5_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T2", storeName = "StoreX", customerHash = "c2",
                phaseStartedAt = 4_500, completedAt = 5_000, offerPayShare = 6.48,
            ),
            odometer = 106.0,
        )
        projector().catchUp()

        val t2Row = analyticsDao.deliveryRecord(analyticsDao.lastDeliveryInSession("S1")!!.eventSequenceId)!!
        assertEquals("the re-priced sibling still proves the job receipted → estimate denied", "NONE", t2Row.payBasis)
        assertNull(t2Row.realizedPay)
    }

    // ── #705 fix round: sequence-ordered apply (F1), F3 null-session cash, F5 SUSPECT block ──

    @Test
    fun `a PAY_ADJUSTMENT sequenced after a DELIVERY_ADJUSTMENT on one row wins in a single batch (#705 F1)`() = runBlocking {
        val seq = seedCorrectableSession(deliveryPay = 10.0, reportedEarnings = 30.0)
        // DA (earlier seq) sets pay 15; PA (later seq) sets pay 20. In true LOG order the PA is last and
        // must win. The old type-partitioned apply ran ALL PAs before ALL DAs, so the DA (15) wrongly won.
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 15.0),
        )
        insert(
            AppEventType.PAY_ADJUSTMENT, "S1", 7_000,
            PayAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 20.0),
        )
        projector().catchUp() // both fold in ONE batch

        val d = analyticsDao.deliveryRecord(seq)!!
        assertEquals("the later-sequenced PAY_ADJUSTMENT wins, not the type-order-last DELIVERY_ADJUSTMENT", 20.0, d.realizedPay!!, 1e-9)
        assertEquals("USER_CORRECTED", d.payBasis)
        assertEquals(20.0 - 5.0 * 0.25, d.netProfit!!, 1e-9)
    }

    @Test
    fun `the PA-after-DA interleave is batch-boundary-invariant (#705 F1 determinism)`() = runBlocking {
        val seq = seedCorrectableSession(deliveryPay = 10.0, reportedEarnings = 30.0)
        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 6_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 15.0),
        )
        insert(
            AppEventType.PAY_ADJUSTMENT, "S1", 7_000,
            PayAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 20.0),
        )
        // One event per batch forces the DA and PA into SEPARATE batches — same final row as one batch.
        val live = projector()
        while (live.processBatch(limit = 1) != null) { /* drain one event at a time */ }

        assertEquals("across batches == single batch: the PA still wins", 20.0, analyticsDao.deliveryRecord(seq)!!.realizedPay!!, 1e-9)
    }

    @Test
    fun `a legacy PAY_ADJUSTMENT on a SUSPECT_FULL_RECEIPT row is blocked like a DELIVERY_ADJUSTMENT (#1428)`() = runBlocking {
        val seq = seedSuspectFullReceiptRow()
        projector().catchUp()
        val suspect = analyticsDao.deliveryRecord(seq)!!
        assertEquals("SUSPECT_FULL_RECEIPT", suspect.payBasis)
        assertNull(suspect.realizedPay)

        insert(
            AppEventType.PAY_ADJUSTMENT, "S1", 6_000,
            PayAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 10.0),
        )
        projector().catchUp()
        val afterPay = analyticsDao.deliveryRecord(seq)!!
        assertEquals("the legacy pay edit leaves the suspect row's money empty and unowned", suspect, afterPay)
        assertNull(afterPay.driverAdjustedAt)

        insert(
            AppEventType.DELIVERY_ADJUSTMENT, "S1", 7_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 10.0, newTip = 2.0),
        )
        projector().catchUp()
        assertEquals("both correction events reach the same row", afterPay, analyticsDao.deliveryRecord(seq))
    }

    @Test
    fun `the v21 refold repairs a suspect row a v20 fold re-priced from a legacy PAY_ADJUSTMENT (#1428)`() = runBlocking {
        val seq = seedSuspectFullReceiptRow()
        projector().catchUp()
        val suspect = analyticsDao.deliveryRecord(seq)!!
        val paSeq = insert(
            AppEventType.PAY_ADJUSTMENT, "S1", 6_000,
            PayAdjustmentPayload(targetEventSequenceId = seq, sessionId = "S1", newPay = 10.0),
        )
        // The erroneous v20 state: the legacy correction put pay back, flipped the basis and stamped ownership.
        analyticsDao.upsertDelivery(
            suspect.copy(realizedPay = 10.0, payBasis = "USER_CORRECTED", netProfit = 9.5, driverAdjustedAt = 6_000),
        )
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = paSeq, projectorVersion = 20))

        projector().catchUp()

        val repaired = analyticsDao.deliveryRecord(seq)!!
        assertNull("the refold drops the double-counted pay", repaired.realizedPay)
        assertEquals("SUSPECT_FULL_RECEIPT", repaired.payBasis)
        assertNull("the blocked correction stamps no ownership", repaired.driverAdjustedAt)
        assertEquals(suspect, repaired)
        assertEquals(21, analyticsDao.getWatermark()!!.projectorVersion)
    }

    /** A prior identity-bearing drop of J1, then an identity-less whole-receipt drop → SUSPECT_FULL_RECEIPT. */
    private suspend fun seedSuspectFullReceiptRow(): Long {
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        // T1: an identity-bearing receipt-share drop → job J1 has now delivered ≥1 drop this session.
        insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 2_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T1", storeName = "StoreX", customerHash = "c1",
                phaseStartedAt = 1_500, completedAt = 2_000, dropRealizedPay = 6.0,
            ),
            odometer = 102.0,
        )
        // T2: identity-less, whole receipt, no apportioned share → SUSPECT_FULL_RECEIPT (money nulled).
        return insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 3_000,
            DeliveryPayload(
                jobId = "J1", taskId = "T2", storeName = "StoreX",
                phaseStartedAt = 2_500, completedAt = 3_000,
                parsedPay = cloud.trotter.log.gig.domain.model.pay.ParsedPay(
                    appPayComponents = listOf(cloud.trotter.log.gig.domain.model.pay.ParsedPayItem("Base Pay", 10.0)),
                    customerTips = emptyList(),
                ),
            ),
            odometer = 104.0,
        )
    }

    @Test(expected = CancellationException::class)
    fun `currentCostPerMile does not swallow CancellationException (retro finding 3)`(): Unit = runBlocking {
        // A blanket `runCatching` around the DataStore read would catch a CancellationException too
        // and quietly degrade to null cpm — violating the drain loop's own never-swallow-cancellation
        // rule (`start`'s `catch (e: CancellationException) { throw e }`, three lines above the old
        // `runCatching`). The fix must let it propagate instead of being caught-and-nulled.
        val cancellingPrefs = mock<AppPreferencesRepository> {
            on { userEconomy } doReturn flow { throw CancellationException("simulated cooperative cancellation") }
        }
        insert(
            AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 0.0,
        )
        insert(
            AppEventType.DELIVERY_COMPLETED, "S1", 2_000,
            DeliveryPayload(jobId = "J1", taskId = "T1", storeName = "StoreX", phaseStartedAt = 1_500, totalPay = 5.0),
            odometer = 4.0,
        )

        val projector = AnalyticsProjector(db, repo, eventDao, analyticsDao, cancellingPrefs)
        projector.catchUp() // must rethrow, not degrade to a null cpm and continue
    }

    // ── #688 phase B: per-leg mileage (batch-boundary determinism + correction precedence) ──

    /**
     * A leg session: start → offer → pickup-arrive → pickup-confirm → delivery-arrive → complete →
     * stop, with odometers so the completion folds milesToStore 0.5 + milesToDropoff 2.4 (realizedMiles
     * 2.9, NOT the legacy 3.2 delta). The DELIVERY_COMPLETED is [deliverySeq].
     */
    private suspend fun seedLegSession(sid: String = "S1"): Long {
        insert(
            AppEventType.DASH_START, sid, 1_000,
            SessionStartPayload(sid, Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0,
        )
        insert(
            AppEventType.OFFER_ACCEPTED, sid, 1_500,
            acceptedOffer(1_500, eval(0.25)),
        )
        insert(
            AppEventType.PICKUP_ARRIVED, sid, 2_000,
            PickupPayload(jobId = "J1", taskId = "P1", storeName = "StoreX", phaseStartedAt = 1_800, arrivedAt = 2_000),
            odometer = 100.5,
        )
        insert(
            AppEventType.PICKUP_CONFIRMED, sid, 2_500,
            PickupPayload(jobId = "J1", taskId = "P1", storeName = "StoreX", phaseStartedAt = 1_800, arrivedAt = 2_000, confirmedAt = 2_500),
            odometer = 100.6,
        )
        insert(
            AppEventType.DELIVERY_ARRIVED, sid, 3_000,
            DeliveryPayload(jobId = "J1", taskId = "D1", storeName = "StoreX", phaseStartedAt = 2_600, arrivedAt = 3_000),
            odometer = 103.0,
        )
        val deliverySeq = insert(
            AppEventType.DELIVERY_COMPLETED, sid, 3_500,
            DeliveryPayload(
                jobId = "J1", taskId = "D1", storeName = "StoreX", customerHash = "c",
                phaseStartedAt = 2_600, arrivedAt = 3_000, completedAt = 3_500, totalPay = 10.0,
            ),
            odometer = 103.2,
        )
        insert(
            AppEventType.DASH_STOP, sid, 4_000,
            SessionStopPayload(sid, endedAt = 4_000, source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = 10.0),
            odometer = 103.5,
        )
        return deliverySeq
    }

    @Test
    fun `1108 overlapping jobs retain session budget across every-event restarts and full refold`() = runBlocking {
        for (legacyFirst in listOf(false, true)) {
            val sid = "overlap-$legacyFirst"
            insert(AppEventType.DASH_START, sid, 0,
                SessionStartPayload(sid, Platform.DoorDash.name, 0, SessionStartSource.INTERACTION, "x"), 100.0)
            insert(AppEventType.DELIVERY_ARRIVED, sid, 1_000,
                DeliveryPayload(jobId = "J1", taskId = "A", phaseStartedAt = 0), 110.0)
            // Inbound anchor = previous drop or dash start; J1 has not completed, so use 100.
            insert(AppEventType.DELIVERY_CONFIRMED, sid, 2_000,
                DeliveryPayload(jobId = "J2", taskId = "B", phaseStartedAt = 0), 110.0)
            insert(AppEventType.DELIVERY_ARRIVED, sid, 3_000,
                DeliveryPayload(jobId = "J1", taskId = "A", phaseStartedAt = 0), 113.0)
            val ids = (if (legacyFirst) listOf("J2" to "B", "J1" to "A") else listOf("J1" to "A", "J2" to "B"))
                .mapIndexed { i, (job, task) ->
                    insert(AppEventType.DELIVERY_COMPLETED, sid, 4_000L + i * 1_000,
                        DeliveryPayload(jobId = job, taskId = task, phaseStartedAt = 0,
                            completedAt = if (task == "A") 4_000 else 5_000, totalPay = 10.0), 120.0)
                }
            while (projector().processBatch(limit = 1) != null) { /* new projector for every event */ }
            val rows = ids.map { analyticsDao.deliveryRecord(it)!! }
            assertEquals(if (legacyFirst) listOf(20.0, 0.0) else listOf(13.0, 7.0), rows.map { it.realizedMiles })
            val session = analyticsDao.sessionRecord(sid)!!
            val state = LegStateCodec.decode(session.legStateJson)
            assertEquals(20.0, state.jobMileageBudgets.getValue("J2").measured, 0.0)
            assertEquals(20.0, state.sessionMeasured, 0.0)
            assertEquals(20.0, state.sessionAllocated, 0.0)
            assertEquals(5_000L, state.completionHighWater)
            rows.forEach { assertEquals(MilesBasis.valueOf(it.milesBasis), it.toDomain().milesBasis) }
            assertEquals(MilesBasis.UNKNOWN, rows[0].copy(milesBasis = "FUTURE_BASIS").toDomain().milesBasis)
            analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = ids.last(), projectorVersion = 13))
            projector().catchUp()
            assertEquals(rows, ids.map { analyticsDao.deliveryRecord(it)!! })
            assertEquals(session, analyticsDao.sessionRecord(sid))
        }
    }

    @Test
    fun `1108 paid saturation overflow preserves unknown cost through period aggregates`() = runBlocking {
        val knownId = seedFullSession(sid = "known")
        val sid = "saturated"
        insert(AppEventType.DASH_START, sid, 0,
            SessionStartPayload(sid, Platform.DoorDash.name, 0, SessionStartSource.INTERACTION, "x"), 100.0)
        repeat(LegState.MAX_JOB_BUDGETS) { i ->
            insert(AppEventType.PICKUP_ARRIVED, sid, (i + 1) * 1_000L,
                PickupPayload(jobId = "live-$i", taskId = "p$i", storeName = "StoreX", phaseStartedAt = 0),
                101.0 + i)
        }
        val overflowId = insert(AppEventType.DELIVERY_COMPLETED, sid, 200_000,
            DeliveryPayload(jobId = "overflow", taskId = "D", customerHash = "c",
                phaseStartedAt = 0, completedAt = 200_000, totalPay = 12.0), 250.0)
        while (projector().processBatch(limit = 1) != null) { /* restore each live budget */ }
        val overflow = analyticsDao.deliveryRecord(overflowId)!!
        assertEquals(12.0, overflow.realizedPay!!, 0.0)
        assertNull(overflow.realizedMiles)
        assertNull(overflow.netProfit)
        assertEquals(MilesBasis.UNKNOWN, overflow.toDomain().milesBasis)
        val known = analyticsDao.deliveryRecord(knownId)!!
        val expectedCost = known.realizedPay!! - known.netProfit!!
        val reader = AnalyticsRepository(analyticsDao, eventDao, db.hudShiftDao())
        for (platform in listOf(null, Platform.DoorDash)) {
            val economics = reader.periodEconomics(AnalyticsPeriod.LIFETIME, platform = platform).first()
            assertEquals(22.0, economics.grossEarnings, 1e-9)
            assertEquals(known.netProfit!!, economics.netProfit, 1e-9)
            assertEquals(12.0, economics.payWithoutNet, 0.0)
            assertEquals(expectedCost, economics.grossEarnings - economics.netProfit - economics.payWithoutNet, 1e-9)
        }
        // Rebuilding the read model must reproduce both the null row and its aggregate exclusion.
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = overflowId, projectorVersion = 13))
        projector().catchUp()
        assertEquals(overflow, analyticsDao.deliveryRecord(overflowId))
        assertEquals(12.0, analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first().payWithoutNet, 0.0)
    }

    @Test
    fun `1108 reset measurement resumes after projector restart`() = runBlocking {
        insert(AppEventType.DASH_START, "reset", 0,
            SessionStartPayload("reset", Platform.DoorDash.name, 0, SessionStartSource.INTERACTION, "x"), 9050.0)
        insert(AppEventType.PICKUP_ARRIVED, "reset", 1_000,
            PickupPayload(jobId = "J2", taskId = "P", storeName = "StoreX", phaseStartedAt = 0), 12.4)
        insert(AppEventType.DELIVERY_ARRIVED, "reset", 2_000,
            DeliveryPayload(jobId = "J2", taskId = "A", phaseStartedAt = 0), 15.4)
        val id = insert(AppEventType.DELIVERY_COMPLETED, "reset", 3_000,
            DeliveryPayload(jobId = "J2", taskId = "A", phaseStartedAt = 0, totalPay = 10.0), 15.4)
        while (projector().processBatch(limit = 1) != null) { /* restore reset anchor */ }
        val row = analyticsDao.deliveryRecord(id)!!
        assertEquals(3.0, row.realizedMiles!!, 1e-9)
        assertEquals(MilesBasis.LEG_SUM, row.toDomain().milesBasis)
        val state = LegStateCodec.decode(analyticsDao.sessionRecord("reset")!!.legStateJson)
        assertEquals(3.0, state.sessionAllocated, 1e-9)
        assertEquals(15.4, state.jobMileageBudgets.getValue("J2").lastOdometer, 0.0)
    }

    @Test
    fun `1108 every-event restart preserves budget and high water and version refold preserves driver miles`() = runBlocking {
        insert(AppEventType.DASH_START, "S1", 1_000,
            SessionStartPayload("S1", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"),
            odometer = 100.0)
        insert(AppEventType.PICKUP_ARRIVED, "S1", 2_000,
            PickupPayload(jobId = "J1", taskId = "P1", storeName = "StoreX", phaseStartedAt = 1_000),
            odometer = 100.4)
        insert(AppEventType.DELIVERY_ARRIVED, "S1", 3_000,
            DeliveryPayload(jobId = "J1", taskId = "A", phaseStartedAt = 2_000), odometer = 106.4)
        val b = insert(AppEventType.DELIVERY_COMPLETED, "S1", 5_000,
            DeliveryPayload(jobId = "J1", taskId = "B", phaseStartedAt = 2_000,
                completedAt = 5_000, totalPay = 10.0), odometer = 108.8)
        val a = insert(AppEventType.DELIVERY_COMPLETED, "S1", 6_000,
            DeliveryPayload(jobId = "J1", taskId = "A", phaseStartedAt = 2_000,
                completedAt = 4_000, totalPay = 10.0), odometer = 108.8)
        while (projector().processBatch(limit = 1) != null) { /* hydrate after every event */ }
        val first = analyticsDao.deliveryRecord(b)!!
        val second = analyticsDao.deliveryRecord(a)!!
        val session = analyticsDao.sessionRecord("S1")!!
        assertEquals(8.8, first.realizedMiles!!, 1e-9)
        assertEquals(0.0, second.realizedMiles!!, 0.0)
        assertEquals(0.0, second.realizedMinutes!!, 0.0)
        assertEquals("BUDGET_CAPPED", second.milesBasis)
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = a, projectorVersion = 13))
        projector().catchUp()
        assertEquals(first, analyticsDao.deliveryRecord(b))
        assertEquals(second, analyticsDao.deliveryRecord(a))
        assertEquals(session, analyticsDao.sessionRecord("S1"))
        insert(AppEventType.DELIVERY_ADJUSTMENT, "S1", 7_000,
            DeliveryAdjustmentPayload(targetEventSequenceId = a, sessionId = "S1", newMiles = 7.0))
        projector().catchUp()
        val corrected = analyticsDao.deliveryRecord(a)!!
        assertEquals(7.0, corrected.realizedMiles!!, 0.0)
        assertNotNull(corrected.driverAdjustedAt)
        assertEquals("BUDGET_CAPPED", corrected.milesBasis)
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = a, projectorVersion = 13))
        projector().catchUp()
        assertEquals(corrected, analyticsDao.deliveryRecord(a))
        assertEquals(first, analyticsDao.deliveryRecord(b))
    }

    @Test
    fun `criterion 5 - leg state round-trips across a batch boundary — incremental == single-drain (#688)`() = runBlocking {
        val seq = seedLegSession()

        // Fold with a boundary that falls BETWEEN PICKUP_ARRIVED (seq 3) and DELIVERY_COMPLETED (seq 6):
        // batch 1 drains through PICKUP_CONFIRMED (seq 4), persisting the pending store leg to
        // session_records.legStateJson; a fresh projector resumes and folds the completion.
        projector().processBatch(limit = 4)
        assertEquals(4L, analyticsDao.getWatermark()!!.watermarkSequenceId)
        val resumed = projector()
        resumed.processBatch(limit = 100)
        assertNull(resumed.processBatch(limit = 100))

        val incremental = analyticsDao.deliveryRecord(seq)!!
        assertEquals("store leg survived the batch boundary", 0.5, incremental.milesToStore!!, 1e-6)
        assertEquals(2.4, incremental.milesToDropoff!!, 1e-6)
        assertEquals(2.9, incremental.realizedMiles!!, 1e-6)

        // Force a from-zero refold (single drain) and prove the row is byte-identical.
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 7, projectorVersion = 99))
        projector().catchUp()
        val refold = analyticsDao.deliveryRecord(seq)!!
        assertEquals(incremental.milesToStore, refold.milesToStore)
        assertEquals(incremental.milesToDropoff, refold.milesToDropoff)
        assertEquals(incremental.realizedMiles, refold.realizedMiles)
        assertEquals(incremental.netProfit, refold.netProfit)
    }

    @Test
    fun `criterion 5 - a garbage legStateJson blob decodes fail-closed to legacy-delta rows, no crash (#688)`() = runBlocking {
        val seq = seedLegSession()
        // Fold through PICKUP_CONFIRMED, then CORRUPT the persisted leg state before the completion folds.
        projector().processBatch(limit = 4)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE session_records SET legStateJson = 'not valid json {{' WHERE sessionId = 'S1'",
        )
        // Resume: the fail-closed decode degrades to empty leg state → the completion falls back to the
        // legacy partition delta (no store/dropoff legs), never a crash.
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        assertNull("garbage blob → no store leg", d.milesToStore)
        assertNull("garbage blob → no dropoff leg", d.milesToDropoff)
        // Lost allocation state fails closed: only the positive deltas since the persisted 100.6
        // reading remain available in the session budget (103.2 - 100.6), despite the larger job span.
        assertEquals(2.6, d.realizedMiles!!, 1e-6)
    }

    @Test
    fun `criterion 7 - reconciliation - per-row leg invariant holds and session odometer reads are unaffected (#688)`() = runBlocking {
        val seq = seedLegSession()
        projector().catchUp()

        val d = analyticsDao.deliveryRecord(seq)!!
        // Per-row invariant: realizedMiles == (milesToStore ?: 0) + milesToDropoff iff milesToDropoff != null.
        assertEquals((d.milesToStore ?: 0.0) + d.milesToDropoff!!, d.realizedMiles!!, 1e-9)

        // Reconciliation bound: 0 ≤ sessionDelta − Σ(row realizedMiles) ≤ residual (store dwell +
        // arrived→completed drift). sessionDelta = 103.5 − 100 = 3.5; Σ legs = 2.9.
        val session = analyticsDao.sessionRecord("S1")!!
        val sessionDelta = session.lastOdometer!! - session.startOdometer!!
        val residual = sessionDelta - d.realizedMiles!!
        assertEquals(3.5, sessionDelta, 1e-6)
        assertTrue("Σ leg miles never exceed the session odometer span", residual >= -1e-9)
        assertTrue("residual is bounded (dwell + drift), not unboundedly large", residual <= 1.0)

        // A period read (pay) is unaffected by leg redistribution — leg columns never touch pay.
        val totals = analyticsDao.deliveryTotals(0, Long.MAX_VALUE).first()
        assertEquals(10.0, totals.pay, 1e-9)
    }
    private suspend fun seedEmptyReportSession(sid: String = "483", reported: Double = 40.14) {
        insert(AppEventType.DASH_START, sid, 1_000,
            SessionStartPayload(sid, Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"))
        insert(AppEventType.DASH_STOP, sid, 2_000,
            SessionStopPayload(sid, 2_000, SessionEndSource.EARLY_OFFLINE, totalEarnings = reported))
    }

    private suspend fun reportCorrection(op: String, value: Double? = null, sid: String = "483", at: Long = 9_000) =
        insert(AppEventType.SESSION_REPORT_CORRECTION, sid, at, SessionReportCorrectionPayload(sid, op, value))

    @Test
    fun `a correction logged BEFORE the session ended is skipped identically in one batch and across a batch boundary (Astra r1 P1)`() = runBlocking {
        // DASH_START(483) → CLEAR(483) → DASH_STOP(483, early_offline, 40.14): the target is LIVE at the
        // correction's log position, so the fold refuses it — whether or not a batch boundary sits before the stop.
        suspend fun seedOutOfOrder() {
            insert(AppEventType.DASH_START, "483", 1_000,
                SessionStartPayload("483", Platform.DoorDash.name, 1_000, SessionStartSource.INTERACTION, "x"))
            reportCorrection(SessionReportOperation.CLEAR, at = 1_500)
            insert(AppEventType.DASH_STOP, "483", 2_000,
                SessionStopPayload("483", 2_000, SessionEndSource.EARLY_OFFLINE, totalEarnings = 40.14))
        }
        seedOutOfOrder()
        projector().catchUp()
        val oneBatch = analyticsDao.sessionRecord("483")!!
        assertEquals(40.14, analyticsDao.grossAndUnattributed(0, 5_000).first().gross, 1e-9)
        assertNull(oneBatch.reportOverrideMode)
        // Wipe and refold with the boundary right before DASH_STOP.
        db.clearAllTables()
        seedOutOfOrder()
        val p = projector()
        p.processBatch(2) // DASH_START + CLEAR
        p.processBatch(2) // DASH_STOP
        val split = analyticsDao.sessionRecord("483")!!
        assertEquals(40.14, analyticsDao.grossAndUnattributed(0, 5_000).first().gross, 1e-9)
        assertNull(split.reportOverrideMode)
        assertEquals(oneBatch.copy(lastEventAt = split.lastEventAt), split.copy(lastEventAt = split.lastEventAt))
    }

    @Test
    fun `phantom report CLEAR SET zero and RESTORE preserve machine column and original events`() = runBlocking {
        seedEmptyReportSession()
        val projector = projector()
        projector.catchUp()
        val machine = analyticsDao.sessionRecord("483")!!
        val originalEvents = eventDao.getEventsAfter(0, 10)
        suspend fun check(gross: Double, effective: Double?) {
            val totals = analyticsDao.grossAndUnattributed(0, 5_000).first()
            assertEquals(gross, totals.gross, 1e-9)
            assertEquals(gross, totals.unattributed, 1e-9)
            assertEquals(0.0, totals.overAttributed, 1e-9)
            val byPlatform = analyticsDao.grossAndUnattributedByPlatform(0, 5_000).first().single()
            assertEquals(gross, byPlatform.gross, 1e-9)
            assertEquals(gross, byPlatform.unattributed, 1e-9)
            val daily = analyticsDao.sessionGrossRows(0, 5_000).first().single()
            assertEquals(gross, daily.gross, 1e-9)
            assertEquals(gross, daily.net, 1e-9)
            val row = analyticsDao.sessionRecord("483")!!
            assertEquals(machine.reportedEarnings, row.reportedEarnings)
            assertEquals(machine.lastEventAt, row.lastEventAt)
            assertEquals(machine.endedAt, row.endedAt)
            assertEquals(effective, row.toDomain(null).reportedEarnings)
            assertEquals(0, row.deliveries)
            assertTrue(analyticsDao.deliveriesBetween(0, Long.MAX_VALUE).isEmpty())
        }
        check(40.14, 40.14)
        reportCorrection(SessionReportOperation.CLEAR)
        projector.catchUp()
        check(0.0, null)
        assertEquals(SessionReportOperation.CLEAR, analyticsDao.sessionRecord("483")!!.reportOverrideMode)
        assertEquals(9_000L, analyticsDao.sessionRecord("483")!!.reportCorrectedAt)
        reportCorrection(SessionReportOperation.SET, 12.5)
        projector.catchUp()
        check(12.5, 12.5)
        reportCorrection(SessionReportOperation.SET, 0.0)
        projector.catchUp()
        check(0.0, 0.0)
        reportCorrection(SessionReportOperation.RESTORE_MACHINE)
        projector.catchUp()
        check(40.14, 40.14)
        assertEquals(machine, analyticsDao.sessionRecord("483"))
        assertEquals(originalEvents, eventDao.getEventsAfter(0, 2))
    }

    @Test
    fun `report correction guards skip missing live and malformed values without writes`() = runBlocking {
        seedEmptyReportSession()
        insert(AppEventType.DASH_START, "live", 3_000,
            SessionStartPayload("live", Platform.DoorDash.name, 3_000, SessionStartSource.INTERACTION, "x"))
        projector().catchUp()
        val before = analyticsDao.sessionsBetween(0, Long.MAX_VALUE)
        reportCorrection(SessionReportOperation.CLEAR, sid = "missing")
        reportCorrection(SessionReportOperation.CLEAR, sid = "live")
        reportCorrection(SessionReportOperation.SET, 20_000.0)
        reportCorrection(SessionReportOperation.SET, -1.0)
        reportCorrection(SessionReportOperation.SET)
        reportCorrection("UNKNOWN")
        // "missing" and "live" are refused by the FOLD at the correction's log position (Astra r1 P1) — not
        // counted as projector adjustment skips; the four value/operation guards still are.
        assertEquals(4, projector().catchUp().adjustmentSkips)
        assertEquals(before, analyticsDao.sessionsBetween(0, Long.MAX_VALUE))
        assertNull(analyticsDao.sessionRecord("missing"))

        // NaN cannot pass the JSON codec; inject the decoded event to test the projector's own guard.
        val watermark = analyticsDao.getWatermark()!!.watermarkSequenceId
        val decodedRepo: AppEventRepo = mock()
        whenever(decodedRepo.getEventsAfter(watermark, 1)).thenReturn(listOf(
            SequencedAppEvent(watermark + 1, AppEvent(
                type = AppEventType.SESSION_REPORT_CORRECTION, occurredAt = 10_000, sessionId = "483",
                payload = SessionReportCorrectionPayload("483", SessionReportOperation.SET, Double.NaN),
            )),
        ))
        val stats = AnalyticsProjector(db, decodedRepo, eventDao, analyticsDao, prefs).processBatch(1)!!
        assertEquals(1, stats.adjustmentSkips)
        assertEquals(before, analyticsDao.sessionsBetween(0, Long.MAX_VALUE))
        assertEquals(watermark + 1, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `correction survives later lifecycle upsert and refolds identically across correction boundary`() = runBlocking {
        seedEmptyReportSession()
        reportCorrection(SessionReportOperation.CLEAR)
        // A later lifecycle write must carry the override hydrated from the earlier batch.
        insert(AppEventType.DASH_STOP, "483", 2_100,
            SessionStopPayload("483", 2_100, SessionEndSource.EARLY_OFFLINE, totalEarnings = 40.14))
        val projector = projector()
        projector.processBatch(3) // split immediately after the correction
        projector.processBatch(1)
        val split = analyticsDao.sessionsBetween(0, Long.MAX_VALUE)
        assertEquals(SessionReportOperation.CLEAR, split.single().reportOverrideMode)
        assertEquals(9_000L, split.single().reportCorrectedAt)
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 99))
        projector.catchUp() // entire list in one batch
        assertEquals(split, analyticsDao.sessionsBetween(0, Long.MAX_VALUE))
    }

    @Test
    fun `legitimate positive early offline report on another session stays untouched`() = runBlocking {
        seedEmptyReportSession()
        seedEmptyReportSession("legitimate", 11.75)
        projector().catchUp()
        val legitimate = analyticsDao.sessionRecord("legitimate")!!
        reportCorrection(SessionReportOperation.CLEAR)
        projector().catchUp()
        assertEquals(legitimate, analyticsDao.sessionRecord("legitimate"))
        assertEquals(11.75, analyticsDao.grossAndUnattributed(0, 5_000).first().gross, 1e-9)
    }

    @Test
    fun `SQL effective report agrees with Kotlin for the full source machine override delivered matrix`() = runBlocking {
        seedEmptyReportSession()
        projector().catchUp()
        val template = analyticsDao.sessionRecord("483")!!
        val hudShiftDao = db.hudShiftDao()
        // #1459: the delivered dimension, as the session's delivery rows (netProfit null, so day.net is the unattributed
        // remainder alone): no rows, one unpriced row, a negative, zero, below, an exact 40.14 tie, above, and a
        // two-row float tie (0.10 + 0.20 against the 0.30 running total).
        val deliveredRows: List<List<Double?>> = listOf(
            emptyList(), listOf(null), listOf(-5.0), listOf(0.0), listOf(20.0), listOf(40.14), listOf(60.0), listOf(0.10, 0.20),
        )
        for (source in listOf(SessionEndSource.SUMMARY_SCREEN, SessionEndSource.EARLY_OFFLINE, null)) {
            for (machine in listOf(null, 0.0, 40.14, -5.0, 0.30)) { // -5.0: Astra r1 P2 — a negative non-summary value is no report
                for (pays in deliveredRows) {
                    analyticsDao.deleteAllDeliveries()
                    pays.forEachIndexed { i, pay -> analyticsDao.upsertDelivery(matrixDelivery(9_000L + i, template.platform, pay)) }
                    val delivered = SessionReportRule.recordedPayOf(pays)
                    for ((mode, value) in listOf(
                        null to null,
                        SessionReportOperation.SET to 12.5,
                        SessionReportOperation.SET to 0.0,
                        SessionReportOperation.SET to null,
                        SessionReportOperation.CLEAR to null,
                    )) {
                        val row = template.copy(reportedEarnings = machine, endSource = source,
                            reportOverrideMode = mode, reportOverride = value)
                        analyticsDao.upsertSession(row)
                        val effective = SessionReportRule.effectiveReported(machine, source, mode, value, delivered)
                        val recorded = delivered ?: 0.0
                        val expected = effective ?: recorded
                        // The unattributed remainder (and the per-day net that folds it in) is floored at 0 by design —
                        // a negative summary-screen report counts in gross but never as "unattributed".
                        val expectedUnattributed = effective?.let { maxOf(it - recorded, 0.0) } ?: 0.0
                        val expectedOverAttributed = effective?.let { maxOf(recorded - it, 0.0) } ?: 0.0
                        val label = "source=$source machine=$machine delivered=$pays mode=$mode value=$value"
                        val expectedSource = ReportSource.of(machine, source, mode, value, delivered)
                        db.openHelper.readableDatabase.query(
                            "SELECT ($REPORT_SOURCE_SQL) FROM session_records s $SESSION_DELIVERY_JOIN_SQL WHERE s.sessionId = '483'",
                        ).use { cursor ->
                            assertTrue(cursor.moveToFirst())
                            assertEquals(label, expectedSource.wire, cursor.getString(0))
                        }
                        val totals = analyticsDao.grossAndUnattributed(0, 5_000).first()
                        assertEquals(label, expected, totals.gross, 1e-9)
                        assertEquals(label, expectedUnattributed, totals.unattributed, 1e-9)
                        assertEquals(label, expectedOverAttributed, totals.overAttributed, 1e-9)
                        val recordedPayBucket = if (expectedSource == ReportSource.RECORDED_PAY) effective!! else 0.0
                        assertEquals(label, recordedPayBucket, totals.recordedPayReported, 1e-9)
                        assertEquals(label, if (expectedSource == ReportSource.RECORDED_PAY) 1 else 0, totals.recordedPayDashes)
                        assertEquals(label, totals.gross, totals.summaryReported + totals.counterReported +
                            totals.recordedPayReported + totals.driverSetReported + totals.recordedWithoutReport +
                            totals.sessionCash, 1e-9)
                        assertEquals(label, effective, row.toDomain(delivered).reportedEarnings)
                        val platform = analyticsDao.grossAndUnattributedByPlatform(0, 5_000).first().single()
                        assertEquals(label, expected, platform.gross, 1e-9)
                        assertEquals(label, expectedUnattributed, platform.unattributed, 1e-9)
                        assertEquals(label, expectedOverAttributed, platform.overAttributed, 1e-9)
                        assertEquals(label, recordedPayBucket, platform.recordedPayReported, 1e-9)
                        val day = analyticsDao.sessionGrossRows(0, 5_000).first().single()
                        assertEquals(label, expected, day.gross, 1e-9)
                        assertEquals(label, expectedUnattributed, day.net, 1e-9)
                        // The row reads that map a session through toDomain carry the same recorded pay (#1459 council).
                        // SQLite may sum the float tie with compensation, so these compare to a tolerance.
                        val recent = analyticsDao.recentSessions(1).first().single()
                        assertNear(label, delivered, recent.deliveredPay)
                        assertNear(label, effective, recent.toDomain().reportedEarnings)
                        assertNear(label, effective, hudShiftDao.latestSession(template.platform).first()!!.toDomain().reportedEarnings)
                        assertNear(label, effective, hudShiftDao.endedSessionsBetween(0, 5_000).first().single().toDomain().reportedEarnings)
                    }
                }
            }
        }
    }

    private fun assertNear(label: String, expected: Double?, actual: Double?) {
        if (expected == null) assertNull(label, actual) else assertEquals(label, expected, actual!!, 1e-9)
    }

    /** One matrix delivery row on session "483": no net, no cash, so only its pay moves the reads. */
    private fun matrixDelivery(seq: Long, platform: String, pay: Double?) = DeliveryRecordEntity(
        eventSequenceId = seq, sessionId = "483", platform = platform, jobId = "J$seq", taskId = "T$seq",
        storeName = null, customerHash = null, addressHash = null, phaseStartedAt = 1_500, arrivedAt = null,
        completedAt = 1_800, deadlineMillis = null, realizedPay = pay, payBasis = "DROP_SHARE", tip = null,
        basePay = null, odometerAtCompletion = null, realizedMiles = null, realizedMinutes = null,
        frozenCostPerMile = null, netProfit = null, costBasis = "NONE",
    )

    @Test
    fun `a delivery assign and unassign move a past early shift's effective report (#1459)`() = runBlocking {
        seedEmptyReportSession(reported = 12.0) // EARLY_OFFLINE with a stale running total of 12
        val orphanSeq = insertOrphanDelivery(pay = 16.0)
        projector().catchUp()
        val reader = AnalyticsRepository(analyticsDao, eventDao, db.hudShiftDao())
        assertEquals(12.0, analyticsDao.grossAndUnattributed(0, 5_000).first().gross, 1e-9)
        assertEquals(12.0, reader.recentSessions(1).first().single().reportedEarnings!!, 1e-9)

        insert(AppEventType.DELIVERY_SESSION_ASSIGN, "483", 6_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = "483"))
        projector().catchUp()
        val assigned = analyticsDao.grossAndUnattributed(0, 5_000).first()
        assertEquals("recorded pay 16 floors the stale 12", 16.0, assigned.gross, 1e-9)
        assertEquals(0.0, assigned.unattributed, 1e-9)
        assertEquals(0.0, assigned.overAttributed, 1e-9)
        assertEquals(16.0, assigned.recordedPayReported, 1e-9)
        assertEquals(1, assigned.recordedPayDashes)
        assertEquals(16.0, reader.recentSessions(1).first().single().reportedEarnings!!, 1e-9)
        assertEquals(16.0, reader.sessionDetail("483").first()!!.session.reportedEarnings!!, 1e-9)
        assertEquals(12.0, analyticsDao.sessionRecord("483")!!.reportedEarnings!!, 1e-9) // the machine column stays

        insert(AppEventType.DELIVERY_SESSION_ASSIGN, null, 7_000,
            DeliverySessionAssignPayload(targetEventSequenceId = orphanSeq, newSessionId = null))
        projector().catchUp()
        val unassigned = analyticsDao.grossAndUnattributed(0, 5_000).first()
        assertEquals(12.0, unassigned.gross, 1e-9)
        assertEquals(12.0, unassigned.counterReported, 1e-9)
        assertEquals(0, unassigned.recordedPayDashes)
        assertEquals(12.0, reader.recentSessions(1).first().single().reportedEarnings!!, 1e-9)
    }

    @Test
    fun `session report changes reconciliation without repricing delivery economics`() = runBlocking {
        seedFullSession()
        projector().catchUp()
        val deliveries = analyticsDao.deliveriesBetween(0, Long.MAX_VALUE)
        reportCorrection(SessionReportOperation.SET, 0.0, sid = "S1")
        projector().catchUp()
        val totals = analyticsDao.grossAndUnattributed(0, 5_000).first()
        assertEquals(0.0, totals.gross, 1e-9)
        assertEquals(10.0, totals.overAttributed, 1e-9)
        reportCorrection(SessionReportOperation.CLEAR, sid = "S1")
        projector().catchUp()
        val cleared = analyticsDao.grossAndUnattributed(0, 5_000).first()
        assertEquals(10.0, cleared.gross, 1e-9)
        assertEquals(0.0, cleared.unattributed, 1e-9)
        assertEquals(0.0, cleared.overAttributed, 1e-9)
        assertEquals(deliveries, analyticsDao.deliveriesBetween(0, Long.MAX_VALUE))
    }


    @Test fun `time evidence and learned snapshots agree incrementally after restart and from zero`() = runBlocking {
        val platform = Platform.entries.first { it != Platform.Unknown }
        val sid = "time-learning"
        insert(AppEventType.DASH_START, sid, 0,
            SessionStartPayload(sid, platform.name, 0, SessionStartSource.INTERACTION, "x"), 100.0)
        insert(AppEventType.OFFER_ACCEPTED, sid, 60_000,
            OfferPayload(offerHash = "time-offer", parsedOffer = ParsedOffer(offerHash = "time-offer",
                orders = listOf(ParsedOrder(0, OrderType.PICKUP, "Store", 1, false, emptySet()))),
                evaluation = null, outcome = AppEventType.OFFER_ACCEPTED, presentedAt = 1000,
                decidedAt = 60_000, returnFlow = Flow.Idle))
        insert(AppEventType.PICKUP_ARRIVED, sid, 240_000,
            PickupPayload(jobId = "time-job", taskId = "pickup", storeName = "Store",
                phaseStartedAt = 120_000, arrivedAt = 240_000), 102.0)
        projector().catchUp()
        insert(AppEventType.PICKUP_CONFIRMED, sid, 540_000,
            PickupPayload(jobId = "time-job", taskId = "pickup", storeName = "Store",
                phaseStartedAt = 120_000, arrivedAt = 240_000, confirmedAt = 540_000), 102.0)
        projector().catchUp()
        insert(AppEventType.DELIVERY_ARRIVED, sid, 1_020_000,
            DeliveryPayload(jobId = "time-job", taskId = "drop", storeName = "Store",
                phaseStartedAt = 540_000, arrivedAt = 1_020_000), 106.0)
        // #1310: persist the metadata-only arrival before a fresh projector folds completion.
        projector().catchUp()
        val seq = insert(AppEventType.DELIVERY_COMPLETED, sid, 1_200_000,
            DeliveryPayload(jobId = "time-job", taskId = "drop", storeName = "Store",
                phaseStartedAt = 540_000, arrivedAt = 1_020_000, completedAt = 1_200_000,
                jobOfferHashes = listOf("time-offer")), 106.0)
        projector().catchUp()
        val delivery = requireNotNull(analyticsDao.deliveryRecord(seq))
        assertEquals(106.0, requireNotNull(delivery.odometerAtArrival), 0.0)
        val dao = db.timeConstantDao()
        val rows = dao.observations(AppEventType.OFFER_ACCEPTED.name).first()
        val learned = TimeConstantRepository(dao).learnedTimeConstants.first()
        assertEquals(1, rows.single().jobOfferCount)
        assertEquals("time-offer", rows.single().soleOfferHash)
        assertEquals(106.0, rows.single().odometerAtArrival!!, 0.0)
        assertEquals(102.0, rows.single().pickupOdometerAtConfirmation!!, 0.0)
        assertEquals(1, rows.single().orderCount)
        assertEquals(true, rows.single().orderCountProven)
        assertEquals(false, rows.single().isShop)
        assertEquals(TimeConstantPair(2.0, 8.0), learned.getValue(platform).median)
        projector().catchUp()
        assertEquals(rows, dao.observations(AppEventType.OFFER_ACCEPTED.name).first())
        assertEquals(learned, TimeConstantRepository(dao).learnedTimeConstants.first())
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = seq, projectorVersion = 14))
        projector().catchUp()
        assertEquals(rows, dao.observations(AppEventType.OFFER_ACCEPTED.name).first())
        assertEquals(learned, TimeConstantRepository(dao).learnedTimeConstants.first())
        assertEquals(21, analyticsDao.getWatermark()!!.projectorVersion)
    }

    @Test
    fun `repeat expense void keeps the first timestamp and counts as a skip`() = runBlocking {
        val expenseId = insert(AppEventType.EXPENSE_LOGGED, "S", 100, ExpenseLoggedPayload("S", ExpenseCategory.FOOD, 5.0, null))
        insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 200, LedgerEntryVoidedPayload(expenseId))
        insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 300, LedgerEntryVoidedPayload(expenseId))

        val stats = projector().catchUp()

        assertEquals(200L, db.ledgerDao().expensesForSession("S").first().single().voidedAt)
        assertEquals(1, stats.adjustmentSkips)
    }

    @Test
    fun `ledger entries and voids project in order and survive wipe and refold`() = runBlocking {
        val ledger = db.ledgerDao()
        val expenseId = insert(AppEventType.EXPENSE_LOGGED, "S", 100, ExpenseLoggedPayload("S", ExpenseCategory.FOOD, 5.0, "lunch"))
        insert(AppEventType.FUEL_FILLUP, "S", 200, FuelFillupPayload("S", 30.0, 10.0, 500.0))
        val voidId = insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 300, LedgerEntryVoidedPayload(expenseId))
        insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 400, LedgerEntryVoidedPayload(9999))
        insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 500, LedgerEntryVoidedPayload(voidId))
        val stats = projector().catchUp()
        assertEquals(2, stats.adjustmentSkips)
        val expenses = ledger.expensesForSession("S").first()
        val fuel = ledger.fuelForSession("S").first()
        assertEquals(1, expenses.size)
        assertEquals(300L, expenses.single().voidedAt)
        assertEquals(1, fuel.size)
        assertNull(fuel.single().voidedAt)
        assertEquals(0.0, ledger.expensesForSession("S").first().filter { it.voidedAt == null }.sumOf { it.amount }, 0.0)
        assertEquals(30.0, ledger.fuelForSession("S").first().filter { it.voidedAt == null }.sumOf { it.totalAmount }, 0.0)

        // A stale projected row must disappear during the real version rebuild.
        ledger.upsertExpense(expenses.single().copy(eventSequenceId = 9999))
        ledger.upsertFuel(fuel.single().copy(eventSequenceId = 9998))
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 5, projectorVersion = 99))
        assertEquals(2, projector().catchUp().adjustmentSkips)
        assertEquals(expenses, ledger.expensesForSession("S").first())
        assertEquals(fuel, ledger.fuelForSession("S").first())

        // Replaying across every event boundary must give the same result as one batch.
        ledger.deleteAllExpenses()
        ledger.deleteAllFuel()
        analyticsDao.setWatermark(analyticsDao.getWatermark()!!.copy(watermarkSequenceId = 0))
        while (projector().processBatch(1) != null) { /* drain */ }
        assertEquals(expenses, ledger.expensesForSession("S").first())
        assertEquals(fuel, ledger.fuelForSession("S").first())
    }

    @Test
    fun `session tagged expense in its own batch preserves every session column`() = runBlocking {
        seedFullSession()
        projector().catchUp()
        val session = analyticsDao.sessionRecord("S1")!!
        // Valid JSON with whitespace detects a hydration and re-encode even if the values agree.
        analyticsDao.upsertSession(session.copy(legStateJson = "  ${session.legStateJson}  "))
        val before = analyticsDao.sessionRecord("S1")!!
        val expenseId = insert(
            AppEventType.EXPENSE_LOGGED, "S1", 5_000,
            ExpenseLoggedPayload("S1", ExpenseCategory.PARKING, 4.5, "meter"),
        )

        val stats = projector().processBatch(limit = 1)!!

        assertEquals(0, stats.adjustmentSkips)
        assertEquals(0, stats.sessions)
        assertEquals(before, analyticsDao.sessionRecord("S1"))
        val expense = db.ledgerDao().expensesForSession("S1").first().single()
        assertEquals(expenseId, expense.eventSequenceId)
        assertEquals(4.5, expense.amount, 0.0)
        assertEquals("meter", expense.note)
    }

    @Test
    fun `fuel void stamps the fuel row and removes its amount from the active total`() = runBlocking {
        val fuelId = insert(AppEventType.FUEL_FILLUP, "S", 100, FuelFillupPayload("S", 30.0, 10.0, 500.0))
        insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 200, LedgerEntryVoidedPayload(fuelId))

        assertEquals(0, projector().catchUp().adjustmentSkips)
        val ledger = db.ledgerDao()
        val fuel = ledger.fuelForSession("S").first().single()
        assertEquals(fuelId, fuel.eventSequenceId)
        assertEquals(200L, fuel.voidedAt)
        assertEquals(0.0, ledger.fuelForSession("S").first().filter { it.voidedAt == null }.sumOf { it.totalAmount }, 0.0)
    }

    @Test
    fun `forward ledger void is a counted skip and the later expense remains active`() = runBlocking {
        val targetId = 2L
        val voidId = insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 100, LedgerEntryVoidedPayload(targetId))
        val expenseId = insert(
            AppEventType.EXPENSE_LOGGED, "S", 200,
            ExpenseLoggedPayload("S", ExpenseCategory.FOOD, 5.0, null),
        )
        assertTrue(targetId > voidId)
        assertEquals(targetId, expenseId)

        // Both decisions are in the same batch, so this guards their apply order.
        assertEquals(1, projector().catchUp().adjustmentSkips)
        val ledger = db.ledgerDao()
        val expected = ledger.expensesForSession("S").first().single()
        assertNull(expected.voidedAt)
        assertEquals(5.0, ledger.expensesForSession("S").first().filter { it.voidedAt == null }.sumOf { it.amount }, 0.0)

        ledger.deleteAllExpenses()
        analyticsDao.setWatermark(analyticsDao.getWatermark()!!.copy(watermarkSequenceId = 0))
        assertEquals(1, projector().processBatch(limit = 1)!!.adjustmentSkips)
        assertEquals(0, projector().processBatch(limit = 1)!!.adjustmentSkips)
        assertEquals(expected, ledger.expensesForSession("S").first().single())
    }

    @Test
    fun `unassigned ledger reads return only null session rows`() = runBlocking {
        val expenseIds = mutableListOf<Long>()
        val fuelIds = mutableListOf<Long>()
        for (sessionId in listOf("S", null, "OTHER", null)) {
            val expenseId = insert(
                AppEventType.EXPENSE_LOGGED, sessionId, 100,
                ExpenseLoggedPayload(sessionId, ExpenseCategory.OTHER, 5.0, null),
            )
            val fuelId = insert(AppEventType.FUEL_FILLUP, sessionId, 200, FuelFillupPayload(sessionId, 30.0))
            if (sessionId == null) {
                expenseIds += expenseId
                fuelIds += fuelId
            }
        }
        projector().catchUp()

        val ledger = db.ledgerDao()
        val expenses = ledger.expensesUnassignedBetween(100, 201).first()
        val fuel = ledger.fuelUnassignedBetween(100, 201).first()
        assertEquals(expenseIds, expenses.map { it.eventSequenceId })
        assertEquals(fuelIds, fuel.map { it.eventSequenceId })
        assertTrue(expenses.all { it.sessionId == null })
        assertTrue(fuel.all { it.sessionId == null })
    }

    @Test
    fun `a session attributed odometer reading upserts no session row`() = runBlocking {
        seedFullSession()
        projector().catchUp()
        val session = analyticsDao.sessionRecord("S1")!!
        // Whitespace detects even a hydrate-and-reencode upsert with unchanged values.
        analyticsDao.upsertSession(session.copy(legStateJson = "  ${session.legStateJson}  "))
        val before = analyticsDao.sessionRecord("S1")!!
        val readingId = insert(AppEventType.ODOMETER_READING, "S1", 5_000,
            OdometerReadingPayload("civic", 52_388, 999.0), odometer = 999.0)

        val stats = projector().processBatch(limit = 1)!!

        assertEquals(0, stats.sessions)
        assertEquals(0, stats.adjustmentSkips)
        assertEquals(before, analyticsDao.sessionRecord("S1"))
        assertEquals(readingId, analyticsDao.getWatermark()!!.watermarkSequenceId)
    }

    @Test
    fun `receipt vehicles project and survive void and refold while old events stay null`() = runBlocking {
        val expenseId = insert(AppEventType.EXPENSE_LOGGED, "S", 100,
            ExpenseLoggedPayload("S", ExpenseCategory.CAR_CARE, 18.4, "wipers", "other-car"))
        insert(AppEventType.FUEL_FILLUP, "S", 200, FuelFillupPayload("S", 42.0, 11.125, 1234.5, "other-car"))
        insert(AppEventType.EXPENSE_LOGGED, "S", 300, ExpenseLoggedPayload("S", ExpenseCategory.FOOD, 5.0))
        insert(AppEventType.FUEL_FILLUP, "S", 400, FuelFillupPayload("S", 30.0))
        insert(AppEventType.LEDGER_ENTRY_VOIDED, null, 500, LedgerEntryVoidedPayload(expenseId))
        val projector = projector()
        projector.catchUp()
        val ledger = db.ledgerDao()
        val expenses = ledger.expensesForSession("S").first()
        val fuel = ledger.fuelForSession("S").first()
        assertEquals(listOf("other-car", null), expenses.map { it.vehicleId })
        assertEquals(listOf("other-car", null), fuel.map { it.vehicleId })
        assertEquals(500L, expenses.first().voidedAt)
        assertEquals(1234.5, fuel.first().odometerMiles!!, 0.0)
        analyticsDao.setWatermark(analyticsDao.getWatermark()!!.copy(projectorVersion = 99))
        projector.catchUp()
        assertEquals(expenses, ledger.expensesForSession("S").first())
        assertEquals(fuel, ledger.fuelForSession("S").first())
    }

}
