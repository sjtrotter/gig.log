package cloud.trotter.log.gig.core.data.analytics

import androidx.room.Room
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsProjectionStateEntity
import cloud.trotter.log.gig.core.database.analytics.DeliveryRecordEntity
import cloud.trotter.log.gig.core.database.event.AppEventEntity
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.acceptedOffer
import cloud.trotter.log.gig.domain.analytics.AnalyticsEventFixtures.evaluation
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryAdjustmentPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayAttributedPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayLine
import cloud.trotter.log.gig.domain.model.event.payload.JobReceiptSettledPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobSettlementLine
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchLine
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchRole
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchedPayload
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptObservedPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.ReceiptScope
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
 * #1490: the projector applies a close attribution (`JOB_OFFER_PAY_ATTRIBUTED`) by filling only unpriced machine rows,
 * within the accepted quote, the same in one batch, in many and on a rebuild. Store names are invented.
 */
@RunWith(RobolectricTestRunner::class)
class JobOfferPayProjectorTest {

    private class Harness {
        val db: GigLogDatabase = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), GigLogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        private val prefs: AppPreferencesRepository = mock { on { userEconomy } doReturn flowOf(UserEconomy()) }
        val projector = AnalyticsProjector(db, AppEventRepo(db, db.appEventDao(), db.effectsFiredDao()), db.appEventDao(), db.analyticsDao(), prefs)
        private var odometer = 100.0

        suspend fun insert(type: AppEventType, at: Long, payload: AppEventPayload?, odo: Double? = null): Long =
            db.appEventDao().insert(
                AppEventEntity(
                    aggregateId = SID,
                    eventType = type,
                    eventPayload = payload?.let(AppEventCodec::encodePayload) ?: "{}",
                    occurredAt = at,
                    metadata = odo?.let { """{"odometer":$it}""" },
                ),
            )

        suspend fun start(at: Long = 1_000) = insert(
            AppEventType.DASH_START, at, SessionStartPayload(SID, Platform.DoorDash.name, at, SessionStartSource.INTERACTION, "x"),
            odo = odometer,
        )

        suspend fun accept(at: Long = 1_100) = insert(
            AppEventType.OFFER_ACCEPTED, at,
            acceptedOffer(at, evaluation(net = 9.0, dist = 3.0, opCpm = 0.25, payAmount = 16.0, dollarsPerMile = 3.0), hash = "hY"),
        )

        /** A delivered drop of [jobId]: unpriced when [estimate] is null, else an `OFFER_PAY` estimate. */
        suspend fun drop(at: Long, taskId: String, jobId: String = "J1", estimate: Double? = null, evidence: String? = null): Long {
            odometer += 2.0
            return insert(
                AppEventType.DELIVERY_COMPLETED, at,
                DeliveryPayload(
                    jobId = jobId, taskId = taskId, storeName = "Alpha Burger", customerHash = "c-$taskId",
                    phaseStartedAt = at - 500, arrivedAt = at - 100, completedAt = at, offerPayShare = estimate,
                    jobOfferHashes = listOf("hY"), receiptScope = ReceiptScope.UNPROVEN, receiptEvidenceId = evidence,
                ),
                odo = odometer,
            )
        }

        suspend fun attributed(at: Long, jobId: String, quoteCents: Long, vararg lines: Pair<String, Long>) = insert(
            AppEventType.JOB_OFFER_PAY_ATTRIBUTED, at,
            JobOfferPayAttributedPayload(SID, jobId, quoteCents, lines.map { (t, c) -> JobOfferPayLine(t, c) }),
        )

        suspend fun edit(at: Long, target: Long, pay: Double? = null, tip: Double? = null, miles: Double? = null) = insert(
            AppEventType.DELIVERY_ADJUSTMENT, at,
            DeliveryAdjustmentPayload(targetEventSequenceId = target, sessionId = SID, newPay = pay, newTip = tip, newMiles = miles),
        )

        suspend fun observed(at: Long, total: Double) = insert(
            AppEventType.RECEIPT_OBSERVED, at,
            ReceiptObservedPayload(
                evidenceId = EVIDENCE, revision = 1, platform = Platform.DoorDash.wire, jobId = "J1",
                subjectTaskId = "t2", firstSeenAt = at, observedAt = at, totalPay = total, isExpanded = false,
                scope = ReceiptScope.UNPROVEN,
            ),
        )

        suspend fun stop(at: Long) = insert(
            AppEventType.DASH_STOP, at,
            SessionStopPayload(SID, endedAt = at, source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = 17.55),
            odo = odometer,
        )

        suspend fun row(seq: Long): DeliveryRecordEntity = db.analyticsDao().deliveryRecord(seq)!!
        suspend fun allRows() = db.analyticsDao().deliveriesBetween(0, Long.MAX_VALUE)
        suspend fun jobCents(jobId: String) = db.analyticsDao().deliveryRecordsForJob(jobId).sumOf { cents(it.realizedPay) ?: 0L }
        suspend fun recordedPay() = db.hudShiftDao().latestSession(Platform.DoorDash.wire).first()?.recordedPay

        fun eventCount(type: AppEventType): Long = db.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM app_events WHERE eventType = '${type.name}'").use { it.moveToFirst(); it.getLong(0) }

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

    private class Stack(val t1: Long, val t2: Long)

    /** A $12 two-drop job: t1 minted unpriced at a mid-stack exit, t2 priced $6 by the close. */
    private suspend fun Harness.paylessStack(): Stack {
        start()
        accept()
        val t1 = drop(1_300, "t1")
        val t2 = drop(1_400, "t2", estimate = 6.0)
        return Stack(t1, t2)
    }

    @Test
    fun `CloseEstimatePreservesOwnership - driver edits, matches and settlements stay as recorded`() = runBlocking {
        // A tip-only and a miles-only edit on the unpriced row: the dasher owns that row now; nothing is filled.
        for (tipEdit in listOf(true, false)) {
            harness().apply {
                val s = paylessStack()
                if (tipEdit) edit(1_450, s.t1, tip = 2.0) else edit(1_450, s.t1, miles = 4.0)
                projector.catchUp()
                val edited = row(s.t1)
                attributed(1_500, "J1", 1200, "t1" to 600L, "t2" to 600L)
                assertEquals(0, projector.catchUp().adjustmentSkips)
                assertEquals(edited, row(s.t1))
            }
        }
        // The dasher's pay on the sibling: the whole job keeps what it recorded.
        harness().apply {
            val s = paylessStack()
            edit(1_450, s.t2, pay = 12.0)
            projector.catchUp()
            val before = allRows()
            attributed(1_500, "J1", 1200, "t1" to 600L, "t2" to 600L)
            assertEquals(1, projector.catchUp().adjustmentSkips)
            assertEquals(before, allRows())
        }
        // A dasher's receipt match covering t2 and clearing t1's estimate: the cleared row is not refilled.
        harness().apply {
            start(); accept()
            val t1 = drop(1_300, "t1", estimate = 8.0, evidence = EVIDENCE)
            val t2 = drop(1_400, "t2", estimate = 8.0, evidence = EVIDENCE)
            observed(1_400, 17.55)
            stop(1_450)
            insert(
                AppEventType.RECEIPT_MATCHED, 1_460,
                ReceiptMatchedPayload(
                    "M1", SID, EVIDENCE, 1755,
                    listOf(
                        ReceiptMatchLine(t2, ReceiptMatchRole.COVERED, 800, PayBasis.OFFER_PAY, 1755),
                        ReceiptMatchLine(t1, ReceiptMatchRole.CLEARED, 800, PayBasis.OFFER_PAY, null),
                    ),
                ),
            )
            projector.catchUp()
            assertEquals(PayBasis.NONE, row(t1).payBasis)
            val before = allRows()
            attributed(1_500, "J1", 1600, "t1" to 800L, "t2" to 800L)
            assertEquals(1, projector.catchUp().adjustmentSkips)
            assertEquals(before, allRows())
        }
        // The close's attribution lands before the receipt and its settlement (the step order): it fills nothing and
        // the settlement still places the receipt on both drops.
        harness().apply {
            start(); accept()
            val t1 = drop(1_300, "t1", estimate = 8.0, evidence = EVIDENCE)
            val t2 = drop(1_400, "t2", estimate = 8.0, evidence = EVIDENCE)
            attributed(1_400, "J1", 1600, "t1" to 800L, "t2" to 800L)
            observed(1_400, 17.55)
            insert(
                AppEventType.JOB_RECEIPT_SETTLED, 1_500,
                JobReceiptSettledPayload(
                    commandId = "settle:J1", sessionId = SID, jobId = "J1", revision = 1, policyVersion = 1,
                    evidenceId = EVIDENCE, evidenceRevision = 1, receiptCents = 1755, cardDropoffCount = 2,
                    lines = listOf(JobSettlementLine("t1", 878), JobSettlementLine("t2", 877)),
                ),
            )
            assertEquals(0, projector.catchUp().adjustmentSkips)
            assertEquals(listOf(878L, 877L), listOf(cents(row(t1).realizedPay), cents(row(t2).realizedPay)))
            assertEquals(PayBasis.DROP_SHARE, row(t1).payBasis)
        }
        // A driver edit after the fill wins by log order.
        harness().apply {
            val s = paylessStack()
            attributed(1_500, "J1", 1200, "t1" to 600L, "t2" to 600L)
            edit(1_600, s.t1, pay = 7.25)
            assertEquals(0, projector.catchUp().adjustmentSkips)
            assertEquals(725L, cents(row(s.t1).realizedPay))
            assertEquals(PayBasis.USER_CORRECTED, row(s.t1).payBasis)
            assertNotNull(row(s.t1).driverAdjustedAt)
        }
        Unit
    }

    @Test
    fun `CloseEstimateConservesQuotedCents - unequal add-ons, odd cents, unassigned dilution, prior estimates`() = runBlocking {
        // Two quotes ($7.00 + $5.01) over three drops: the plan's odd cents land exactly; the job sums to its quote.
        harness().apply {
            start(); accept()
            val a = drop(1_300, "t1")
            val b = drop(1_350, "t2")
            drop(1_400, "t3", estimate = 1.67)
            attributed(1_500, "J1", 1201, "t1" to 700L, "t2" to 334L, "t3" to 167L)
            assertEquals(0, projector.catchUp().adjustmentSkips)
            assertEquals(700L, cents(row(a).realizedPay))
            assertEquals(334L, cents(row(b).realizedPay))
            assertEquals(PayBasis.OFFER_PAY, row(a).payBasis)
            assertEquals(1201L, jobCents("J1"))
        }
        // $10.00 quoted for three orders, one unassigned: its share is never placed on the delivered drops.
        harness().apply {
            start(); accept()
            val a = drop(1_300, "t1")
            drop(1_400, "t2", estimate = 3.33)
            attributed(1_500, "J1", 1000, "t1" to 333L, "t2" to 333L)
            assertEquals(0, projector.catchUp().adjustmentSkips)
            assertEquals(333L, cents(row(a).realizedPay))
            assertEquals(666L, jobCents("J1"))
        }
        // An earlier estimate of $8.00 on the sibling: filling $6.00 would pass the $12.00 quote, so nothing moves.
        harness().apply {
            start(); accept()
            val a = drop(1_300, "t1")
            drop(1_400, "t2", estimate = 8.0)
            attributed(1_500, "J1", 1200, "t1" to 600L, "t2" to 600L)
            assertEquals(1, projector.catchUp().adjustmentSkips)
            assertNull(row(a).realizedPay)
            assertEquals(PayBasis.NONE, row(a).payBasis)
            assertEquals(800L, jobCents("J1"))
        }
        // Lines summing past their own quote are malformed: the fold skips the event before any row is read.
        harness().apply {
            start(); accept()
            val a = drop(1_300, "t1")
            attributed(1_500, "J1", 1000, "t1" to 1001L)
            assertEquals(0, projector.catchUp().adjustmentSkips)
            assertEquals(PayBasis.NONE, row(a).payBasis)
        }
        Unit
    }

    /** One fill, one ceiling refusal, a target with no row, and a target logged only after its attribution. */
    private suspend fun Harness.mixedLog() {
        start(); accept()
        drop(1_200, "t1"); drop(1_210, "t2", estimate = 6.0)
        attributed(1_220, "J1", 1200, "t1" to 600L, "t2" to 600L)
        drop(1_300, "u1", jobId = "J2"); drop(1_310, "u2", jobId = "J2", estimate = 9.0)
        attributed(1_320, "J2", 1200, "u1" to 600L, "u2" to 600L)
        drop(1_400, "v1", jobId = "J3")
        attributed(1_420, "J3", 1000, "v1" to 500L, "v9" to 500L)
        attributed(1_500, "J4", 800, "w1" to 800L)
        drop(1_510, "w1", jobId = "J4")
        stop(2_000)
    }

    @Test
    fun `CloseEstimateIncrementalEqualsRefold - one event per batch, one batch and a rebuild agree, missing targets count`() = runBlocking {
        val incremental = harness().apply { mixedLog() }
        val skips = incremental.foldOneByOne()
        val single = harness().apply { mixedLog() }
        assertEquals(skips, single.projector.catchUp().adjustmentSkips)
        assertEquals("the J2 refusal, J3's missing v9 and J4's later w1", 3, skips)
        assertEquals(single.allRows(), incremental.allRows())
        val filled = single.allRows().filter { it.payBasis == PayBasis.OFFER_PAY && it.originalPayBasis == PayBasis.NONE }
        assertEquals(listOf("t1", "v1"), filled.map { it.taskId }.sorted())
        assertNull(single.allRows().single { it.taskId == "w1" }.realizedPay)

        incremental.db.analyticsDao().setWatermark(AnalyticsProjectionStateEntity(watermarkSequenceId = 99, projectorVersion = 1))
        assertEquals(skips, incremental.projector.catchUp().adjustmentSkips)
        assertEquals(single.allRows(), incremental.allRows())
    }

    @Test
    fun `CloseEstimateUpdatesRecordedPayFlow - the shift's recorded pay moves on the correction alone`() = runBlocking {
        val h = harness()
        h.paylessStack()
        h.projector.catchUp()
        assertEquals(600L, cents(h.recordedPay()))
        val completions = h.eventCount(AppEventType.DELIVERY_COMPLETED)

        h.attributed(1_500, "J1", 1200, "t1" to 600L, "t2" to 600L)
        h.projector.catchUp()
        assertEquals(1200L, cents(h.recordedPay()))
        assertEquals("no new machine observation", completions, h.eventCount(AppEventType.DELIVERY_COMPLETED))
    }

    private companion object {
        const val SID = "S1"
        const val EVIDENCE = "receipt:t2:1400"

        fun cents(pay: Double?) = pay?.let { Math.round(it * 100) }
    }
}
