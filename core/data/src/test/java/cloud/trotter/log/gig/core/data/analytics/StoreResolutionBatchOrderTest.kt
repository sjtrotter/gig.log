package cloud.trotter.log.gig.core.data.analytics

import androidx.room.Room
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsProjectionStateEntity
import cloud.trotter.log.gig.core.database.analytics.DeliveryRecordEntity
import cloud.trotter.log.gig.core.database.analytics.OfferRecordEntity
import cloud.trotter.log.gig.core.database.analytics.PickupRecordEntity
import cloud.trotter.log.gig.core.database.analytics.StoreEntity
import cloud.trotter.log.gig.core.database.event.AppEventEntity
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.acceptedOffer
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.evaluation
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * #1763: store resolution sees only the offers, jobs and job rows logged up to its trigger, so one batch, one event
 * per batch, any split in between and a version rebuild link the same offers and fold the same rows. Store names are
 * invented. Non-vacuity: on master the one-batch fold links each late-logged offer, or the offer a late pickup makes
 * nominable, to the earlier job.
 */
@RunWith(RobolectricTestRunner::class)
class StoreResolutionBatchOrderTest {

    private data class Snapshot(
        val offers: List<OfferRecordEntity>,
        val deliveries: List<DeliveryRecordEntity>,
        val pickups: List<PickupRecordEntity>,
        val stores: List<StoreEntity>,
    )

    private class Harness {
        val db: GigLogDatabase = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), GigLogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        private val prefs: AppPreferencesRepository = mock { on { userEconomy } doReturn flowOf(UserEconomy()) }
        val projector = AnalyticsProjector(db, AppEventRepo(db, db.appEventDao(), db.effectsFiredDao()), db.appEventDao(), db.analyticsDao(), prefs)

        suspend fun insert(type: AppEventType, at: Long, payload: AppEventPayload): Long =
            db.appEventDao().insert(
                AppEventEntity(aggregateId = SID, eventType = type, eventPayload = AppEventCodec.encodePayload(payload), occurredAt = at),
            )

        suspend fun start(at: Long) =
            insert(AppEventType.DASH_START, at, SessionStartPayload(SID, Platform.DoorDash.name, at, SessionStartSource.INTERACTION, "x"))

        suspend fun pickup(job: String, at: Long, store: String = STORE_A) = insert(
            AppEventType.PICKUP_CONFIRMED, at,
            PickupPayload(jobId = job, taskId = "p-$job", storeName = store, phaseStartedAt = at - 100, confirmedAt = at, activity = "PICKUP"),
        )

        suspend fun drop(job: String, at: Long, hashes: List<String> = emptyList(), store: String = STORE_A) = insert(
            AppEventType.DELIVERY_COMPLETED, at,
            DeliveryPayload(
                jobId = job, taskId = "d-$job", storeName = store, customerHash = "c-$job", phaseStartedAt = at - 500,
                arrivedAt = at - 100, completedAt = at, totalPay = 7.0, jobOfferHashes = hashes,
            ),
        )

        /** An accept logged at [loggedAt] whose `decidedAt` is [decidedAt] (a pool accept carries its earlier leave time). */
        suspend fun accepted(loggedAt: Long, decidedAt: Long, hash: String, store: String = STORE_A) = insert(
            AppEventType.OFFER_ACCEPTED, loggedAt,
            acceptedOffer(decidedAt, evaluation(net = 6.0, dist = 3.0, opCpm = 0.25).copy(merchantName = store), hash = hash),
        )

        suspend fun stop(at: Long) =
            insert(AppEventType.DASH_STOP, at, SessionStopPayload(SID, at, SessionEndSource.EARLY_OFFLINE, platform = Platform.DoorDash.name))

        suspend fun foldInBatchesOf(limit: Int) {
            while (projector.processBatch(limit = limit) != null) { /* drain */ }
        }

        suspend fun rebuild() {
            db.analyticsDao().setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 999, projectorVersion = 1))
            projector.catchUp()
        }

        suspend fun offer(seq: Long): OfferRecordEntity = db.analyticsDao().offerRecord(seq)!!
        suspend fun delivery(seq: Long): DeliveryRecordEntity = db.analyticsDao().deliveryRecord(seq)!!

        suspend fun snapshot() = Snapshot(
            offers = db.analyticsDao().offerRecordsInSession(SID),
            deliveries = db.analyticsDao().deliveriesBetween(0, Long.MAX_VALUE),
            pickups = db.analyticsDao().pickupsForSession(SID).first(),
            stores = db.analyticsDao().allStores(),
        )
    }

    private val harnesses = mutableListOf<Harness>()

    @After
    fun tearDown() = harnesses.forEach { it.db.close() }

    /**
     * Folds [log] once per batch shape: one batch, one event per batch, every intermediate split, and a version
     * rebuild over the per-event result. Asserts every shape ends on the same rows, that a repeated catch-up changes
     * nothing, and returns the one-batch harness with the log's sequence ids for shape-specific checks.
     */
    private fun <T> foldEveryWay(log: suspend Harness.() -> T): Pair<Harness, T> = runBlocking {
        fun harness() = Harness().also { harnesses += it }
        val single = harness()
        val ids = single.log()
        single.projector.catchUp()
        val expected = single.snapshot()

        val eventCount = single.db.appEventDao().maxSequenceId().first()!!.toInt()
        for (limit in 1 until eventCount) {
            val split = harness().apply { log() }
            split.foldInBatchesOf(limit)
            assertEquals("batches of $limit fold the rows one batch does", expected, split.snapshot())
            if (limit == 1) {
                split.rebuild()
                assertEquals("a version rebuild folds the rows one batch does", expected, split.snapshot())
            }
        }

        assertEquals(0, single.projector.catchUp().events)
        assertEquals("a repeated catch-up is a no-op", expected, single.snapshot())
        single to ids
    }

    private class LateAccept(val j1Drop: Long, val p: Long, val j5Drop: Long)

    @Test
    fun `lateLoggedAcceptLinksToExactLaterJob - P links to J5 in every batch shape`() { // non-vacuous
        val (h, ids) = foldEveryWay {
            start(1_000)
            pickup(J1, 10_000) // phase started 9,900
            val j1Drop = drop(J1, 20_000) // no offer hash: the time-based path
            val p = accepted(loggedAt = 30_000, decidedAt = 5_000, hash = "hP")
            pickup(J5, 32_000)
            val j5Drop = drop(J5, 40_000, hashes = listOf("hP"))
            stop(90_000)
            LateAccept(j1Drop, p, j5Drop)
        }
        runBlocking {
            val p = h.offer(ids.p)
            assertEquals(J5, p.linkedJobId)
            val j1 = h.delivery(ids.j1Drop)
            val j5 = h.delivery(ids.j5Drop)
            assertNotNull(j5.storeKey)
            assertEquals("both visits key the same store", j5.storeKey, j1.storeKey)
            assertEquals(j5.storeKey, p.storeKey)
        }
    }

    private class LatePickup(val p: Long, val j2Drop: Long)

    @Test
    fun `a pickup logged after its job's drop is invisible to that drop's resolution - P links to J2`() { // non-vacuous
        val (h, ids) = foldEveryWay {
            start(1_000)
            val p = accepted(loggedAt = 2_000, decidedAt = 2_000, hash = "hP")
            drop(J1, 20_000) // no offer hash and no pickup yet: anchorless when it resolves
            pickup(J2, 25_000)
            val j2Drop = drop(J2, 30_000, hashes = listOf("hP"))
            pickup(J1, 35_000) // J1's pickup, logged after its drop; P was decided before this pickup started
            stop(90_000)
            LatePickup(p, j2Drop)
        }
        runBlocking {
            val p = h.offer(ids.p)
            assertEquals(J2, p.linkedJobId)
            val j2Key = h.delivery(ids.j2Drop).storeKey
            assertNotNull(j2Key)
            assertEquals(j2Key, p.storeKey)
        }
    }

    private class Nominees(val eligible: Long, val later: Long)

    @Test
    fun `cutoffAppliesBeforeNominationLimit - the earlier eligible offer is nominated over a later-logged one`() { // non-vacuous
        val (h, ids) = foldEveryWay {
            start(1_000)
            val eligible = accepted(loggedAt = 4_000, decidedAt = 4_000, hash = "hE")
            pickup(J1, 10_000)
            drop(J1, 20_000)
            // Logged after J1's drop, decided later than the eligible offer: it would win `decidedAt DESC LIMIT 1`.
            val later = accepted(loggedAt = 30_000, decidedAt = 5_000, hash = "hF")
            stop(90_000)
            Nominees(eligible, later)
        }
        runBlocking {
            assertEquals(J1, h.offer(ids.eligible).linkedJobId)
            assertNull(h.offer(ids.later).linkedJobId)
        }
    }

    private class Candidates(val x1: Long, val x2: Long, val y: Long)

    @Test
    fun `exactAndAnchorlessCandidatesRespectSequence - a later-logged hash row waits for the job logged after it`() { // non-vacuous
        val (h, ids) = foldEveryWay {
            start(1_000)
            // Anchored exact path: two accepts share one content hash; J1 completes between them.
            val x1 = accepted(loggedAt = 2_000, decidedAt = 2_000, hash = "hX")
            pickup(J1, 10_000)
            drop(J1, 20_000, hashes = listOf("hX"))
            val x2 = accepted(loggedAt = 21_000, decidedAt = 21_000, hash = "hX")
            pickup(J2, 25_000)
            drop(J2, 30_000, hashes = listOf("hX"))
            // Anchorless path (no pickup row): K1 names hY before any hY accept is logged; K2 names it after.
            drop(K1, 40_000, hashes = listOf("hY"), store = STORE_B)
            val y = accepted(loggedAt = 45_000, decidedAt = 45_000, hash = "hY", store = STORE_B)
            drop(K2, 50_000, hashes = listOf("hY"), store = STORE_B)
            stop(90_000)
            Candidates(x1, x2, y)
        }
        runBlocking {
            assertEquals(J1, h.offer(ids.x1).linkedJobId)
            assertEquals(J2, h.offer(ids.x2).linkedJobId)
            val y = h.offer(ids.y)
            assertEquals(K2, y.linkedJobId)
            assertNull("an anchorless link carries no store key", y.storeKey)
        }
    }

    private companion object {
        const val SID = "S1"
        const val J1 = "J1"
        const val J2 = "J2"
        const val J5 = "J5"
        const val K1 = "K1"
        const val K2 = "K2"
        const val STORE_A = "Store A"
        const val STORE_B = "Store B"
    }
}
