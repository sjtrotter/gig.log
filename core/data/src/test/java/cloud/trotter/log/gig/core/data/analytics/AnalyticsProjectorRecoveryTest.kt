package cloud.trotter.log.gig.core.data.analytics

import androidx.room.Room
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.core.database.analytics.AnalyticsProjectionStateEntity
import cloud.trotter.log.gig.core.database.event.AppEventDao
import cloud.trotter.log.gig.core.database.event.AppEventEntity
import cloud.trotter.log.gig.domain.analytics.LegStateCodec
import cloud.trotter.log.gig.domain.analytics.MilesBasis
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.ManualDeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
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

/** #1330: what a projector restart restores of the #1108 mileage and minutes allocation, against an in-memory Room DB. */
@RunWith(RobolectricTestRunner::class)
class AnalyticsProjectorRecoveryTest {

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

    @Test
    fun `lost leg state keeps conservative miles and the completion high-water`() = runBlocking {
        for (blob in listOf("not valid json {{", null, "  ")) {
            val sid = "lost-${blob?.length}"
            start(sid, 1_000, 100.0)
            val first = insert(AppEventType.DELIVERY_COMPLETED, sid, 2_000,
                DeliveryPayload(jobId = "J0", taskId = "T0", customerHash = "c0", phaseStartedAt = 1_000,
                    completedAt = 2_000, totalPay = 5.0), 100.0)
            // A hand-added delivery never advances the high-water, live or restored.
            insert(AppEventType.MANUAL_DELIVERY, sid, 3_400,
                ManualDeliveryPayload(sessionId = sid, pay = 4.0, completedAt = 3_400))
            insert(AppEventType.PICKUP_ARRIVED, sid, 2_500,
                PickupPayload(jobId = "J1", taskId = "P1", storeName = "StoreX", phaseStartedAt = 2_000, arrivedAt = 2_500),
                100.5)
            insert(AppEventType.PICKUP_CONFIRMED, sid, 2_600,
                PickupPayload(jobId = "J1", taskId = "P1", storeName = "StoreX", phaseStartedAt = 2_000, arrivedAt = 2_500,
                    confirmedAt = 2_600), 100.6)
            projector().catchUp()
            val firstRow = analyticsDao.deliveryRecord(first)!!
            db.openHelper.writableDatabase.execSQL(
                "UPDATE session_records SET legStateJson = ? WHERE sessionId = ?", arrayOf<Any?>(blob, sid),
            )

            insert(AppEventType.DELIVERY_ARRIVED, sid, 3_000,
                DeliveryPayload(jobId = "J1", taskId = "D1", storeName = "StoreX", phaseStartedAt = 2_600, arrivedAt = 3_000),
                103.0)
            val second = insert(AppEventType.DELIVERY_COMPLETED, sid, 3_500,
                DeliveryPayload(jobId = "J1", taskId = "D1", storeName = "StoreX", customerHash = "c1",
                    phaseStartedAt = 2_600, arrivedAt = 3_000, completedAt = 3_500, totalPay = 10.0), 103.2)
            stop(sid, 4_000, 103.5)
            projector().catchUp()

            val row = analyticsDao.deliveryRecord(second)!!
            assertNull("$blob: the pending store leg is lost", row.milesToStore)
            assertNull("$blob: the pending dropoff leg is lost", row.milesToDropoff)
            // Only the travel read since the persisted 100.6 reading is spendable (103.2 - 100.6), below the
            // job's 3.2-mile span from the previous drop.
            assertEquals(2.6, row.realizedMiles!!, 1e-6)
            assertEquals(MilesBasis.LEGACY_SPAN.name, row.milesBasis)
            assertEquals("$blob: time from the restored high-water only", 1_500 / 60_000.0, row.realizedMinutes!!, 1e-12)
            assertEquals(firstRow, analyticsDao.deliveryRecord(first))
            assertEquals(3_500L, LegStateCodec.decode(analyticsDao.sessionRecord(sid)!!.legStateJson).completionHighWater)
        }
    }

    @Test
    fun `a null-odometer completion keeps the inbound anchor across pages`() = runBlocking {
        val sid = "anchor"
        start(sid, 0, 100.0)
        insert(AppEventType.DELIVERY_ARRIVED, sid, 1_000,
            DeliveryPayload(jobId = "J1", taskId = "A", phaseStartedAt = 0, arrivedAt = 1_000), 102.0)
        // J1 allocates its two-mile leg, leaving three measured miles unspent in the session.
        val ids = listOf(
            insert(AppEventType.DELIVERY_COMPLETED, sid, 2_000,
                DeliveryPayload(jobId = "J1", taskId = "A", customerHash = "ca", phaseStartedAt = 0, arrivedAt = 1_000,
                    completedAt = 2_000, totalPay = 10.0), 105.0),
            insert(AppEventType.DELIVERY_COMPLETED, sid, 3_000,
                DeliveryPayload(jobId = "J2", taskId = "B", customerHash = "cb", phaseStartedAt = 0,
                    completedAt = 3_000, totalPay = 10.0)),
            insert(AppEventType.DELIVERY_COMPLETED, sid, 4_000,
                DeliveryPayload(jobId = "J3", taskId = "C", customerHash = "cc", phaseStartedAt = 0,
                    completedAt = 4_000, totalPay = 10.0), 107.0),
        )
        val stopId = stop(sid, 5_000, 107.0)

        while (projector().processBatch(limit = 1) != null) { /* a page boundary before every event */ }
        val paged = ids.map { analyticsDao.deliveryRecord(it)!! }
        val pagedSession = analyticsDao.sessionRecord(sid)!!
        assertEquals("J3 measures from J1's drop, not the dash start", 2.0, paged[2].realizedMiles!!, 1e-9)

        analyticsDao.setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = stopId, projectorVersion = 13))
        projector().catchUp()
        assertEquals(paged, ids.map { analyticsDao.deliveryRecord(it)!! })
        assertEquals(pagedSession, analyticsDao.sessionRecord(sid))
    }

    private suspend fun insert(
        type: AppEventType,
        sessionId: String,
        at: Long,
        payload: AppEventPayload,
        odometer: Double? = null,
    ): Long = eventDao.insert(
        AppEventEntity(
            aggregateId = sessionId,
            eventType = type,
            eventPayload = AppEventCodec.encodePayload(payload),
            occurredAt = at,
            metadata = odometer?.let { """{"odometer":$it}""" },
        ),
    )

    private suspend fun start(sid: String, at: Long, odometer: Double) = insert(
        AppEventType.DASH_START, sid, at,
        SessionStartPayload(sid, Platform.DoorDash.name, at, SessionStartSource.INTERACTION, "x"), odometer,
    )

    private suspend fun stop(sid: String, at: Long, odometer: Double) = insert(
        AppEventType.DASH_STOP, sid, at,
        SessionStopPayload(sid, endedAt = at, source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = 30.0), odometer,
    )
}
