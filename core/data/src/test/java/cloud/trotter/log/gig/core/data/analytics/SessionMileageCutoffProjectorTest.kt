package cloud.trotter.log.gig.core.data.analytics

import androidx.room.Room
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.core.database.analytics.AnalyticsProjectionStateEntity
import cloud.trotter.log.gig.core.database.event.AppEventDao
import cloud.trotter.log.gig.core.database.event.AppEventEntity
import cloud.trotter.log.gig.domain.analytics.MilesBasis
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionMilesCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionMilesOperation
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.OdometerWitness
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * #1708: a stale shift's `DASH_STOP` carries the mileage cutoff frozen at its last online evidence, and the projector
 * measures the shift to it. Through the real projector and an in-memory Room DB: a shift that started at 100 miles,
 * last showed online at 110 and was ended late at 122.93 records 10 miles, in one batch, with a page boundary before
 * every event, and after a rebuild; nothing attributed to it after its stop moves the endpoint; the dasher's miles
 * correction still wins; its delivery's pay, miles and net stay as minted. A stop with no cutoff folds as before, and a cutoff
 * whose reading was missing leaves the miles unknown.
 */
@RunWith(RobolectricTestRunner::class)
class SessionMileageCutoffProjectorTest {

    private lateinit var db: GigLogDatabase
    private lateinit var analyticsDao: AnalyticsDao
    private lateinit var eventDao: AppEventDao
    private lateinit var repo: AppEventRepo
    private lateinit var prefs: AppPreferencesRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), GigLogDatabase::class.java)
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

    private suspend fun insert(type: AppEventType, sessionId: String, at: Long, payload: AppEventPayload, odometer: Double? = null) =
        eventDao.insert(
            AppEventEntity(
                aggregateId = sessionId,
                eventType = type,
                eventPayload = AppEventCodec.encodePayload(payload),
                occurredAt = at,
                metadata = odometer?.let { """{"odometer":$it}""" },
            ),
        )

    private suspend fun start(sid: String, platform: Platform, at: Long, odometer: Double) = insert(
        AppEventType.DASH_START, sid, at, SessionStartPayload(sid, platform.name, at, SessionStartSource.INTERACTION, "x"), odometer,
    )

    private suspend fun stop(sid: String, platform: Platform, at: Long, odometer: Double, cutoff: OdometerWitness?) = insert(
        AppEventType.DASH_STOP, sid, at,
        SessionStopPayload(sid, endedAt = at, source = SessionEndSource.EARLY_OFFLINE, platform = platform.name, mileageCutoff = cutoff),
        odometer,
    )

    /**
     * The stale Uber shift (100 → last online at 110 → ended at 122.93, a delivery inside it, a leg event after its stop
     * at 130), a DoorDash shift with a historical stop (200 → 215), and an Uber shift whose cutoff reading was missing.
     * Returns the delivery's sequence id.
     */
    private suspend fun seed(): Long {
        start(STALE, Platform.Uber, 1_000, 100.0)
        insert(AppEventType.PICKUP_ARRIVED, STALE, 2_000,
            PickupPayload(jobId = "J1", taskId = "P1", storeName = "StoreX", phaseStartedAt = 1_500, arrivedAt = 2_000), 102.0)
        insert(AppEventType.DELIVERY_ARRIVED, STALE, 3_000,
            DeliveryPayload(jobId = "J1", taskId = "D1", phaseStartedAt = 2_500, arrivedAt = 3_000), 106.0)
        val delivery = insert(AppEventType.DELIVERY_COMPLETED, STALE, 3_500,
            DeliveryPayload(jobId = "J1", taskId = "D1", customerHash = "c1", phaseStartedAt = 2_500, arrivedAt = 3_000,
                completedAt = 3_500, totalPay = 10.0), 107.0)
        stop(STALE, Platform.Uber, 50_000, 122.93, OdometerWitness(at = 4_000, totalMiles = 110.0))
        insert(AppEventType.DELIVERY_CONFIRMED, STALE, 60_000,
            DeliveryPayload(jobId = "J1", taskId = "D1", phaseStartedAt = 2_500, arrivedAt = 3_000), 130.0)

        start(HISTORICAL, Platform.DoorDash, 70_000, 200.0)
        stop(HISTORICAL, Platform.DoorDash, 80_000, 215.0, cutoff = null)

        start(MISSING, Platform.Uber, 90_000, 300.0)
        stop(MISSING, Platform.Uber, 99_000, 340.0, OdometerWitness(at = 91_000, totalMiles = null))
        return delivery
    }

    /** The delivery's frozen economics: pay, miles, cost basis and net. */
    private suspend fun economics(sequenceId: Long) = analyticsDao.deliveryRecord(sequenceId)!!.let {
        listOf(it.realizedPay, it.realizedMiles, it.frozenCostPerMile, it.netProfit)
    }

    private suspend fun machineMiles(sid: String) = analyticsDao.sessionRecord(sid)!!.toDomain(null).machineMiles

    @Test
    fun `a stale shift measures 10 miles to its cutoff across batch boundaries and a rebuild`() = runBlocking {
        val delivery = seed()
        val projector = projector()
        projector.processBatch(4) // up to and including the delivery
        val minted = economics(delivery)
        while (projector.processBatch(1) != null) Unit // a page boundary before every later event

        val stale = analyticsDao.sessionRecord(STALE)!!
        assertEquals(100.0, stale.startOdometer!!, 1e-9)
        assertEquals("the endpoint is the cutoff, not 122.93 nor the later 130", 110.0, stale.lastOdometer!!, 1e-9)
        assertEquals(10.0, machineMiles(STALE)!!, 1e-9)
        assertEquals("the delivery's pay, miles and net are frozen as minted", minted, economics(delivery))
        assertEquals("a stop with no cutoff keeps the metadata endpoint", 15.0, machineMiles(HISTORICAL)!!, 1e-9)
        assertNull("a cutoff whose reading was missing leaves the miles unknown", machineMiles(MISSING))
        assertNull(analyticsDao.sessionRecord(MISSING)!!.lastOdometer)

        val paged = analyticsDao.sessionsBetween(0, Long.MAX_VALUE)
        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 0))
        projector.catchUp()
        assertEquals("a rebuild in one batch folds the same shifts", paged, analyticsDao.sessionsBetween(0, Long.MAX_VALUE))
        assertEquals(minted, economics(delivery))
    }

    @Test
    fun `the dasher's miles correction wins over the cutoff and restoring it returns the 10 measured miles`() = runBlocking {
        seed()
        insert(AppEventType.SESSION_MILES_CORRECTION, STALE, 110_000,
            SessionMilesCorrectionPayload(STALE, SessionMilesOperation.SET, 4.5))
        val projector = projector()
        projector.catchUp()
        val corrected = analyticsDao.sessionRecord(STALE)!!.toDomain(null)
        assertEquals(4.5, corrected.miles!!, 1e-9)
        assertEquals(10.0, corrected.machineMiles!!, 1e-9)

        insert(AppEventType.SESSION_MILES_CORRECTION, STALE, 120_000,
            SessionMilesCorrectionPayload(STALE, SessionMilesOperation.RESTORE_MACHINE, null))
        projector.catchUp()
        assertEquals(10.0, analyticsDao.sessionRecord(STALE)!!.toDomain(null).miles!!, 1e-9)
    }

    /** An offer the shift's end left untaken: logged at the end, so stamped with the late odometer. */
    private fun notTaken(at: Long, hash: String) = OfferPayload(
        offerHash = hash,
        parsedOffer = ParsedOffer(offerHash = hash, payAmount = 8.0, distanceMiles = 3.0),
        outcome = AppEventType.OFFER_NOT_TAKEN,
        presentedAt = at - 40_000,
        decidedAt = at,
        returnFlow = Flow.Idle,
    )

    @Test
    fun `an end-time outcome past the cutoff leaves a close-out completion only the 10 miles to it`() = runBlocking {
        start(CLOSE_OUT, Platform.Uber, 1_000, 100.0)
        insert(AppEventType.OFFER_NOT_TAKEN, CLOSE_OUT, 49_000, notTaken(49_000, "late"), 122.93)
        stop(CLOSE_OUT, Platform.Uber, 50_000, 122.93, OdometerWitness(at = 4_000, totalMiles = 110.0))
        val closeOut = insert(AppEventType.DELIVERY_COMPLETED, CLOSE_OUT, 50_500,
            DeliveryPayload(jobId = "J9", taskId = "D9", customerHash = "c9", phaseStartedAt = 2_000,
                completedAt = 50_500, totalPay = 5.0), 123.0)
        val projector = projector()
        while (projector.processBatch(1) != null) Unit // a page boundary before every event

        val paged = economics(closeOut)
        assertEquals("the close-out spends the miles to the cutoff, not the silence's", 10.0, paged[1]!!, 1e-9)
        assertEquals(10.0, machineMiles(CLOSE_OUT)!!, 1e-9)

        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 0))
        projector.catchUp()
        assertEquals("a rebuild in one batch mints the same row", paged, economics(closeOut))
        assertEquals(10.0, machineMiles(CLOSE_OUT)!!, 1e-9)
    }

    @Test
    fun `with no reading at the cutoff, a close-out completion after an end-time outcome folds UNKNOWN miles`() = runBlocking {
        start(CLOSE_OUT, Platform.Uber, 1_000, 100.0)
        insert(AppEventType.OFFER_NOT_TAKEN, CLOSE_OUT, 49_000, notTaken(49_000, "late"), 122.93)
        stop(CLOSE_OUT, Platform.Uber, 50_000, 122.93, OdometerWitness(at = 4_000, totalMiles = null))
        val closeOut = insert(AppEventType.DELIVERY_COMPLETED, CLOSE_OUT, 50_500,
            DeliveryPayload(jobId = "J9", taskId = "D9", customerHash = "c9", phaseStartedAt = 2_000,
                completedAt = 50_500, totalPay = 5.0), 123.0)
        val projector = projector()
        while (projector.processBatch(1) != null) Unit // a page boundary before every event

        val paged = analyticsDao.deliveryRecord(closeOut)!!
        assertNull("the silence's miles are not spent, and no 0.0 is made up", paged.realizedMiles)
        assertEquals(MilesBasis.UNKNOWN.name, paged.milesBasis)
        assertNull("the shift's miles are unknown too", machineMiles(CLOSE_OUT))
        val pagedEconomics = economics(closeOut)

        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 0))
        projector.catchUp()
        assertEquals("a rebuild in one batch mints the same row", pagedEconomics, economics(closeOut))
        assertEquals(MilesBasis.UNKNOWN.name, analyticsDao.deliveryRecord(closeOut)!!.milesBasis)
    }

    @Test
    fun `a real stop replaces an inferred close's endpoint, and then the endpoint stays fixed`() = runBlocking {
        start(ORPHAN, Platform.DoorDash, 1_000, 100.0)
        insert(AppEventType.OFFER_NOT_TAKEN, ORPHAN, 2_000, notTaken(2_000, "o1"), 110.0)
        start(NEXT, Platform.DoorDash, 3_000, 111.0) // infers ORPHAN closed at 110
        stop(ORPHAN, Platform.DoorDash, 4_000, 115.0, cutoff = null)
        stop(ORPHAN, Platform.DoorDash, 5_000, 120.0, cutoff = null) // a repeated stop: the endpoint is confirmed
        val projector = projector()
        while (projector.processBatch(1) != null) Unit

        assertEquals(SessionEndSource.EARLY_OFFLINE, analyticsDao.sessionRecord(ORPHAN)!!.endSource)
        assertEquals(15.0, machineMiles(ORPHAN)!!, 1e-9)
        val paged = analyticsDao.sessionsBetween(0, Long.MAX_VALUE)

        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 0))
        projector.catchUp()
        assertEquals(paged, analyticsDao.sessionsBetween(0, Long.MAX_VALUE))
    }

    private companion object {
        const val CLOSE_OUT = "uber-close-out"
        const val ORPHAN = "dd-orphan"
        const val NEXT = "dd-next"
        const val STALE = "uber-stale"
        const val HISTORICAL = "dd-historical"
        const val MISSING = "uber-missing"
    }
}
