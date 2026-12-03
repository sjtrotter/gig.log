package cloud.trotter.log.gig.core.data.analytics

import androidx.room.Room
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsProjectionStateEntity
import cloud.trotter.log.gig.core.database.analytics.DeliveryRecordEntity
import cloud.trotter.log.gig.core.database.analytics.OfferRecordEntity
import cloud.trotter.log.gig.core.database.event.AppEventEntity
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.acceptedOffer
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.evaluation
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.analytics.checks.ShiftCheck
import cloud.trotter.log.gig.domain.analytics.timeline.JobCard
import cloud.trotter.log.gig.domain.analytics.timeline.OfferTie
import cloud.trotter.log.gig.domain.evaluation.NetProfit
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeclineEvidence
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryAdjustmentPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnswerUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnsweredPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieLine
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.ReceiptScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * #1606: the projector applies the dasher's tie answer and its undo with no table of its own: the chosen offer becomes
 * accepted and linked to the job, the job's deliveries take its estimate only when none has pay, the check clears, and
 * one batch, many and a rebuild fold the same. Store names are invented. Non-vacuity: on master the two event types do
 * not exist.
 */
@RunWith(RobolectricTestRunner::class)
class OfferTieProjectorTest {

    private class Harness {
        val db: GigLogDatabase = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), GigLogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        private val prefs: AppPreferencesRepository = mock { on { userEconomy } doReturn flowOf(UserEconomy()) }
        val projector = AnalyticsProjector(db, AppEventRepo(db, db.appEventDao(), db.effectsFiredDao()), db.appEventDao(), db.analyticsDao(), prefs)
        private var odometer = 100.0

        suspend fun insert(type: AppEventType, at: Long, payload: AppEventPayload, odo: Double? = null): Long =
            db.appEventDao().insert(
                AppEventEntity(
                    aggregateId = SID,
                    eventType = type,
                    eventPayload = AppEventCodec.encodePayload(payload),
                    occurredAt = at,
                    metadata = odo?.let { """{"odometer":$it}""" },
                ),
            )

        suspend fun start(at: Long) = insert(
            AppEventType.DASH_START, at, SessionStartPayload(SID, Platform.DoorDash.name, at, SessionStartSource.INTERACTION, "x"),
            odo = odometer,
        )

        /** A drop of the tied job with no offer: NONE, or RECEIPT_TOTAL when [receipt] is set. */
        suspend fun drop(at: Long, task: String, receipt: Double? = null): Long {
            odometer += 2.0
            return insert(
                AppEventType.DELIVERY_COMPLETED, at,
                DeliveryPayload(
                    jobId = JOB, taskId = task, storeName = "Store A", customerHash = "c-$task", phaseStartedAt = at - 500,
                    arrivedAt = at - 100, completedAt = at, totalPay = receipt,
                    receiptScope = if (receipt == null) ReceiptScope.UNPROVEN else null,
                ),
                odo = odometer,
            )
        }

        /** A pooled offer at the shift end that tied on [JOB]: not taken, or a demoted (inferred) decline. */
        suspend fun tied(at: Long, hash: String, pay: Double, demoted: Boolean = false): Long {
            val outcome = if (demoted) AppEventType.OFFER_DECLINED else AppEventType.OFFER_NOT_TAKEN
            return insert(
                outcome, at,
                OfferPayload(
                    offerHash = hash,
                    parsedOffer = ParsedOffer(offerHash = hash, payAmount = pay, distanceMiles = 3.0),
                    outcome = outcome,
                    presentedAt = at - 40_000,
                    decidedAt = at - 30_000,
                    returnFlow = Flow.Idle,
                    offerInstanceId = "doordash:${at - 40_000}",
                    ambiguousJobIds = listOf(JOB),
                    declineEvidence = if (demoted) DeclineEvidence.SHEET_WINDOW else null,
                ),
            )
        }

        suspend fun stop(at: Long) = insert(
            AppEventType.DASH_STOP, at, SessionStopPayload(SID, endedAt = at, source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = 0.0),
            odo = odometer,
        )

        suspend fun answer(at: Long, offer: Long, vararg lines: OfferTieLine) =
            insert(AppEventType.OFFER_TIE_ANSWERED, at, OfferTieAnsweredPayload(SID, JOB, offer, lines.toList()))

        suspend fun undo(at: Long, offer: Long) =
            insert(AppEventType.OFFER_TIE_ANSWER_UNDONE, at, OfferTieAnswerUndonePayload(SID, JOB, offer))

        suspend fun payEdit(at: Long, target: Long, pay: Double) = insert(
            AppEventType.DELIVERY_ADJUSTMENT, at, DeliveryAdjustmentPayload(targetEventSequenceId = target, sessionId = SID, newPay = pay),
        )

        suspend fun row(seq: Long): DeliveryRecordEntity = db.analyticsDao().deliveryRecord(seq)!!
        suspend fun offer(seq: Long): OfferRecordEntity = db.analyticsDao().offerRecord(seq)!!
        suspend fun allRows() = db.analyticsDao().deliveriesBetween(0, Long.MAX_VALUE)
        suspend fun allOffers() = db.analyticsDao().offerRecordsInSession(SID)

        suspend fun checks(): List<ShiftCheck> = ShiftChecksRepository(
            AnalyticsRepository(db.analyticsDao(), db.appEventDao(), db.hudShiftDao()),
            ShiftTimelineRepository(db.analyticsDao()),
            ReceiptMatchRepository(db.receiptDao(), db.receiptMatchDao()),
        ).checks(SID).first()

        suspend fun card(): JobCard? =
            ShiftTimelineRepository(db.analyticsDao()).timeline(SID, running = false).first().filterIsInstance<JobCard>().firstOrNull { it.jobId == JOB }

        /** Fold one event per batch until drained; returns the summed counted skips. */
        suspend fun foldOneByOne(): Int {
            var skips = 0
            while (true) skips += (projector.processBatch(limit = 1) ?: break).adjustmentSkips
            return skips
        }
    }

    private val harnesses = mutableListOf<Harness>()
    private fun harness() = Harness().also { harnesses += it }

    @After
    fun tearDown() = harnesses.forEach { it.db.close() }

    /** A two-drop tied job with no pay, and two pooled offers that tied on it: A $8.01 and B $9.00 ([demotedB]: B declined). */
    private class Tie(val d1: Long, val d2: Long, val a: Long, val b: Long)

    private suspend fun Harness.tie(demotedB: Boolean = false, receipt: Double? = null): Tie {
        start(1_000)
        val d1 = drop(60_000, "T1", receipt)
        val d2 = drop(70_000, "T2")
        val a = tied(90_000, "hA", 8.01)
        val b = tied(90_000, "hB", 9.00, demoted = demotedB)
        stop(90_000)
        return Tie(d1, d2, a, b)
    }

    @Test
    fun `a two-candidate tie answered - the offer is accepted and linked, the drops take its estimate, the check clears`() = runBlocking { // non-vacuous
        val h = harness()
        val t = h.tie()
        h.projector.catchUp()
        assertEquals(listOf(ShiftCheck.OfferNotMatched(JOB, listOf(t.a, t.b))), h.checks().filterIsInstance<ShiftCheck.OfferNotMatched>())
        val before = listOf(h.row(t.d1), h.row(t.d2))
        val otherBefore = h.offer(t.b)

        h.answer(200_000, t.a, OfferTieLine(t.d1, null, PayBasis.NONE, 401), OfferTieLine(t.d2, null, PayBasis.NONE, 400))
        assertEquals(0, h.projector.catchUp().adjustmentSkips)

        val chosen = h.offer(t.a)
        assertEquals(AppEventType.OFFER_ACCEPTED.name, chosen.outcome)
        assertEquals(JOB, chosen.linkedJobId)
        assertEquals("the other candidate keeps its outcome", otherBefore, h.offer(t.b))
        for ((prior, cents) in before.zip(listOf(401L, 400L))) {
            val after = h.row(prior.eventSequenceId)
            assertEquals(cents / 100.0, after.realizedPay!!, 0.0)
            assertEquals(PayBasis.OFFER_PAY, after.payBasis)
            assertNull("an estimate, never the dasher's", after.driverAdjustedAt)
            assertEquals(NetProfit.realized(after.realizedPay, after.realizedMiles, after.frozenCostPerMile), after.netProfit)
            assertEquals(prior, after.copy(realizedPay = prior.realizedPay, payBasis = prior.payBasis, netProfit = prior.netProfit))
        }
        assertTrue(h.checks().none { it is ShiftCheck.OfferNotMatched })
        assertEquals(t.a, h.card()!!.tieAnswerOfferSeq)
    }

    @Test
    fun `a demoted entry chosen is accepted, and its undo restores the decline`() = runBlocking { // non-vacuous
        val h = harness()
        val t = h.tie(demotedB = true)
        h.projector.catchUp()
        val declined = h.offer(t.b)
        assertEquals(AppEventType.OFFER_DECLINED.name, declined.outcome)

        h.answer(200_000, t.b)
        assertEquals(0, h.projector.catchUp().adjustmentSkips)
        assertEquals(AppEventType.OFFER_ACCEPTED.name, h.offer(t.b).outcome)
        assertEquals(listOf(450L, 450L).map { it / 100.0 }, listOf(h.row(t.d1).realizedPay, h.row(t.d2).realizedPay))

        h.undo(210_000, t.b)
        assertEquals(0, h.projector.catchUp().adjustmentSkips)
        assertEquals(declined, h.offer(t.b))
    }

    @Test
    fun `undo restores the offer and the drops exactly, and the check returns`() = runBlocking { // non-vacuous
        val h = harness()
        val t = h.tie()
        h.projector.catchUp()
        val rows = h.allRows()
        val offers = h.allOffers()
        val checks = h.checks()

        h.answer(200_000, t.a)
        h.projector.catchUp()
        h.undo(210_000, t.a)
        assertEquals(0, h.projector.catchUp().adjustmentSkips)

        assertEquals(rows, h.allRows())
        assertEquals(offers, h.allOffers())
        assertEquals(checks, h.checks())
        assertEquals("a second undo is a counted skip", 1, h.run { undo(220_000, t.a); projector.catchUp().adjustmentSkips })
    }

    @Test
    fun `a second write of one Confirm, or an answer for an answered job, is a counted skip`() = runBlocking { // non-vacuous
        val h = harness()
        val t = h.tie()
        h.answer(200_000, t.a)
        h.answer(200_001, t.a)
        h.answer(200_002, t.b)
        assertEquals(2, h.projector.catchUp().adjustmentSkips)
        assertEquals(AppEventType.OFFER_NOT_TAKEN.name, h.offer(t.b).outcome)
        assertEquals(listOf(4.01, 4.0), listOf(h.row(t.d1).realizedPay, h.row(t.d2).realizedPay))
    }

    @Test
    fun `a job with receipt pay keeps every row as recorded and the answer still links the offer`() = runBlocking { // non-vacuous
        val h = harness()
        val t = h.tie(receipt = 12.0)
        h.projector.catchUp()
        val rows = h.allRows()
        assertEquals(PayBasis.RECEIPT_TOTAL, h.row(t.d1).payBasis)

        h.answer(200_000, t.a)
        assertEquals(0, h.projector.catchUp().adjustmentSkips)
        assertEquals(rows, h.allRows())
        assertEquals(JOB, h.offer(t.a).linkedJobId)
        assertTrue(h.checks().none { it is ShiftCheck.OfferNotMatched })
    }

    @Test
    fun `a driver-owned row is never overwritten, by the answer or by its undo`() = runBlocking { // non-vacuous
        // An edit before the answer: the job has pay, so no row takes the estimate.
        val early = harness()
        val e = early.tie()
        early.projector.catchUp()
        early.payEdit(150_000, e.d1, 6.0)
        early.projector.catchUp()
        val rows = early.allRows()
        early.answer(200_000, e.a)
        assertEquals(0, early.projector.catchUp().adjustmentSkips)
        assertEquals(rows, early.allRows())

        // An edit after the answer: the undo removes the estimate the dasher left and keeps the dasher's pay.
        val late = harness()
        val l = late.tie()
        late.answer(200_000, l.a)
        late.payEdit(205_000, l.d1, 6.0)
        late.undo(210_000, l.a)
        assertEquals(0, late.projector.catchUp().adjustmentSkips)
        assertEquals(6.0, late.row(l.d1).realizedPay!!, 0.0)
        assertEquals(PayBasis.USER_CORRECTED, late.row(l.d1).payBasis)
        assertNull(late.row(l.d2).realizedPay)
        assertEquals(PayBasis.NONE, late.row(l.d2).payBasis)
        assertEquals(AppEventType.OFFER_NOT_TAKEN.name, late.offer(l.a).outcome)
    }

    private suspend fun Harness.mixedLog() {
        val t = tie(demotedB = true)
        answer(200_000, t.a)
        undo(210_000, t.a)
        answer(220_000, t.b)
        answer(230_000, t.a) // refused: B answers the job
    }

    @Test
    fun `one event per batch, one batch and a version rebuild fold the same rows`() = runBlocking { // non-vacuous
        val incremental = harness().apply { mixedLog() }
        val skips = incremental.foldOneByOne()
        val single = harness().apply { mixedLog() }
        assertEquals(skips, single.projector.catchUp().adjustmentSkips)
        assertEquals(1, skips)
        assertEquals(single.allRows(), incremental.allRows())
        assertEquals(single.allOffers(), incremental.allOffers())
        assertEquals(listOf(PayBasis.OFFER_PAY, PayBasis.OFFER_PAY), single.allRows().map { it.payBasis })
        val b = single.db.analyticsDao().offerRecordsWithSourceInSession(SID).single { it.offer.offerHash == "hB" }
        assertEquals(AppEventType.OFFER_ACCEPTED.name, b.offer.outcome)
        assertTrue(OfferTie.answers(JOB, b.toTimeline()))

        incremental.db.analyticsDao().setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 1))
        incremental.projector.catchUp()
        assertEquals(single.allRows(), incremental.allRows())
        assertEquals(single.allOffers(), incremental.allOffers())
    }

    /**
     * #1606 review round 2, the sequence Sol named: offer P and a demoted rival D tie on J1; once the guard lapses P links
     * to later same-store work J5, keeping its tie list and its earlier leave time. In a one-batch fold every offer row
     * exists before store resolution runs, so J1's time-based resolution claims P (linkedJobId = J1); folded one event
     * at a time, J5's hash link claims it first. Either way P is no answer: no tie event was ever written.
     */
    private suspend fun Harness.claimedLog() {
        start(1_000)
        insert(AppEventType.PICKUP_CONFIRMED, 10_000, PickupPayload(jobId = JOB, taskId = "T1", storeName = "Store A",
            phaseStartedAt = 9_900, confirmedAt = 10_000, activity = "PICKUP"))
        drop(20_000, "T1")
        val p = acceptedOffer(5_000, evaluation(net = 6.0, dist = 3.0, opCpm = 0.25).copy(merchantName = "Store A"), hash = "hP")
            .copy(linkedJobId = J5, ambiguousJobIds = listOf(JOB))
        insert(AppEventType.OFFER_ACCEPTED, 30_000, p)
        insert(AppEventType.PICKUP_CONFIRMED, 32_000, PickupPayload(jobId = J5, taskId = "T5", storeName = "Store A",
            phaseStartedAt = 31_900, confirmedAt = 32_000, activity = "PICKUP", jobOfferHashes = listOf("hP")))
        insert(
            AppEventType.DELIVERY_COMPLETED, 40_000,
            DeliveryPayload(
                jobId = J5, taskId = "T5", storeName = "Store A", customerHash = "c-T5", phaseStartedAt = 39_500,
                arrivedAt = 39_900, completedAt = 40_000, jobOfferHashes = listOf("hP"), receiptScope = ReceiptScope.UNPROVEN,
            ),
        )
        tied(90_000, "hD", 9.0, demoted = true)
        stop(90_000)
    }

    @Test
    fun `a pool-accepted offer the rebuild links to the job it tied on is no answer - same cards, check open, no Undo`() = runBlocking { // non-vacuous
        val incremental = harness().apply { claimedLog() }
        incremental.foldOneByOne()
        val rebuild = harness().apply { claimedLog() }
        rebuild.projector.catchUp()
        suspend fun timeline(h: Harness) = ShiftTimelineRepository(h.db.analyticsDao()).timeline(SID, running = false).first()

        // Non-vacuity: the two fold orders really do leave P linked to different jobs.
        assertEquals(J5, incremental.allOffers().single { it.offerHash == "hP" }.linkedJobId)
        assertEquals(JOB, rebuild.allOffers().single { it.offerHash == "hP" }.linkedJobId)

        assertEquals(timeline(incremental), timeline(rebuild))
        for (h in listOf(incremental, rebuild)) {
            val p = h.allOffers().single { it.offerHash == "hP" }.eventSequenceId
            val d = h.allOffers().single { it.offerHash == "hD" }.eventSequenceId
            assertEquals(listOf(ShiftCheck.OfferNotMatched(JOB, listOf(p, d))), h.checks().filterIsInstance<ShiftCheck.OfferNotMatched>())
            val cards = timeline(h).filterIsInstance<JobCard>()
            assertTrue("no card offers Undo offer choice", cards.all { it.tieAnswerOfferSeq == null })
            assertEquals(listOf(p), cards.single { it.jobId == J5 }.offerEventSequenceIds)
            // An undo of an answer that never happened is a counted skip.
            h.undo(200_000, p)
            assertEquals(1, h.projector.catchUp().adjustmentSkips)
        }
    }

    private companion object {
        const val J5 = "J5"
        const val SID = "S1"
        const val JOB = "J1"
    }
}
