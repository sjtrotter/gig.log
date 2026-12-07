package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.EventMetadata
import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1330: the #1108 per-job and per-session mileage budgets at their edges, folded purely with synthetic events. */
class RecordFoldsMileageBudgetTest {

    @Test
    fun `unanchored job with a measured leg is unknown`() {
        // No dash-start odometer. J2's pickup sets the leg anchor at 100; J1's first reading is its arrival at 110,
        // so J1's leg is 10 but its budget, seeded at 110 with no inbound anchor, has measured nothing.
        val (outcomes, ctx) = fold(
            dashStart(odo = null),
            pickupConfirmed(1_000, "J2", 100.0),
            deliveryArrived(2_000, "J1", "A", 110.0),
            delivery(3_000, "J1", "A", 110.0),
        )
        val row = outcomes.last().delivery!!
        assertEquals(10.0, row.milesToDropoff!!, 0.0)
        assertNull(row.realizedMiles)
        assertNull(row.netProfit)
        assertEquals(MilesBasis.UNKNOWN, row.milesBasis)
        assertEquals("an unknown row allocates nothing", 0.0, ctx!!.legState.sessionAllocated, 0.0)
    }

    @Test
    fun `an unanchored job keeps the travel it measured after its seed`() {
        val (outcomes, _) = fold(
            dashStart(odo = null),
            pickupConfirmed(1_000, "J2", 100.0),
            deliveryArrived(2_000, "J1", "A", 110.0),
            delivery(3_000, "J1", "A", 113.0),
        )
        val row = outcomes.last().delivery!!
        assertEquals(3.0, row.realizedMiles!!, 1e-9)
        assertEquals(MilesBasis.BUDGET_CAPPED, row.milesBasis)
    }

    @Test
    fun `an anchored job that measured zero folds a genuine zero`() {
        val (outcomes, _) = fold(
            dashStart(odo = 100.0),
            deliveryArrived(1_000, "J1", "A", 100.0),
            delivery(2_000, "J1", "A", 100.0),
        )
        val row = outcomes.last().delivery!!
        assertEquals(0.0, row.realizedMiles!!, 0.0)
        assertEquals(MilesBasis.LEG_SUM, row.milesBasis)
    }

    @Test
    fun `bookkeeping does not measure mileage`() {
        val (_, before) = fold(
            dashStart(odo = 100.0),
            deliveryArrived(1_000, "J1", "A", 105.0),
        )
        val ctx = before!!
        val jobPayload = DeliveryPayload(jobId = "J1", taskId = "A", phaseStartedAt = 0)
        for (type in BOOKKEEPING) {
            for (payload in listOf(null, jobPayload)) {
                val after = RecordFolds.foldEvent(ev(type, 5_000, payload, 999.0), ctx, CPM).context ?: continue
                assertEquals("$type leaves the budgets alone", ctx.legState, after.legState)
                assertEquals("$type leaves the session odometer alone", ctx.lastOdometer, after.lastOdometer)
            }
        }
        // Control: the same stamp on a lifecycle event does measure.
        val measured = RecordFolds.foldEvent(
            ev(AppEventType.DELIVERY_NAV_STARTED, 5_000, jobPayload, 999.0), ctx, CPM,
        ).context!!
        assertTrue(measured.legState.sessionMeasured > ctx.legState.sessionMeasured)
        assertNotEquals(ctx.legState.jobMileageBudgets, measured.legState.jobMileageBudgets)
    }

    @Test
    fun `miles basis ignores rounding noise`() {
        // The leg sums 0.9 - 0.1 in one step; the session sums (0.2 - 0.1) + (0.9 - 0.2), one ulp less.
        val (outcomes, ctx) = fold(
            dashStart(odo = 0.1),
            ev(AppEventType.OFFER_RECEIVED, 500, null, 0.2),
            deliveryArrived(1_000, "J1", "A", 0.9),
            delivery(2_000, "J1", "A", 0.9),
        )
        val row = outcomes.last().delivery!!
        val legSum = row.milesToDropoff!!
        assertTrue("the session cap is below the leg sum", row.realizedMiles!! < legSum)
        assertEquals("the allocation stays exactly capped", ctx!!.legState.sessionMeasured, row.realizedMiles, 0.0)
        assertEquals(MilesBasis.LEG_SUM, row.milesBasis)
    }

    @Test
    fun `a material session shortfall is budget capped`() {
        // Another job's legacy drop spends the session's ten miles before J1's ten-mile leg completes.
        val (outcomes, _) = fold(
            dashStart(odo = 100.0),
            deliveryArrived(1_000, "J1", "A", 110.0),
            delivery(2_000, "J2", "B", 110.0),
            delivery(3_000, "J1", "A", 110.0),
        )
        val row = outcomes.last().delivery!!
        assertEquals(10.0, row.milesToDropoff!!, 0.0)
        assertEquals(0.0, row.realizedMiles!!, 0.0)
        assertEquals(MilesBasis.BUDGET_CAPPED, row.milesBasis)
    }

    private var seq = 0L

    private fun ev(type: AppEventType, at: Long, payload: AppEventPayload?, odo: Double?) = SequencedAppEvent(
        sequenceId = ++seq,
        event = AppEvent(type = type, occurredAt = at, sessionId = SID, payload = payload),
        metadata = odo?.let { EventMetadata(odometer = it) },
    )

    private fun dashStart(odo: Double?) = ev(
        AppEventType.DASH_START, 0,
        SessionStartPayload(SID, Platform.DoorDash.name, startedAt = 0, source = SessionStartSource.INTERACTION, startScreen = "x"),
        odo,
    )

    private fun pickupConfirmed(at: Long, jobId: String, odo: Double) = ev(
        AppEventType.PICKUP_CONFIRMED, at,
        PickupPayload(jobId = jobId, taskId = "P-$jobId", storeName = "StoreX", phaseStartedAt = at - 300_000,
            arrivedAt = at - 60_000, confirmedAt = at),
        odo,
    )

    private fun deliveryArrived(at: Long, jobId: String, taskId: String, odo: Double) = ev(
        AppEventType.DELIVERY_ARRIVED, at,
        DeliveryPayload(jobId = jobId, taskId = taskId, storeName = "StoreX", phaseStartedAt = at - 300_000, arrivedAt = at),
        odo,
    )

    private fun delivery(at: Long, jobId: String, taskId: String, odo: Double) = ev(
        AppEventType.DELIVERY_COMPLETED, at,
        DeliveryPayload(jobId = jobId, taskId = taskId, storeName = "StoreX", customerHash = "cust-$taskId",
            phaseStartedAt = at - 600_000, completedAt = at, totalPay = 10.0),
        odo,
    )

    private fun fold(vararg events: SequencedAppEvent): Pair<List<FoldOutcome>, SessionFoldContext?> {
        var ctx: SessionFoldContext? = null
        val outcomes = events.map { e -> RecordFolds.foldEvent(e, ctx, CPM).also { ctx = it.context ?: ctx } }
        return outcomes to ctx
    }

    private companion object {
        const val SID = "budget"
        const val CPM = 0.30

        /** Corrections, ledger entries and evidence: each describes a past row or the dasher's own records. */
        val BOOKKEEPING = listOf(
            AppEventType.DELIVERY_RECEIPT_REPRICE,
            AppEventType.RECEIPT_OBSERVED,
            AppEventType.PAY_ADJUSTMENT,
            AppEventType.DELIVERY_ADJUSTMENT,
            AppEventType.EXPENSE_LOGGED,
            AppEventType.ODOMETER_READING,
            AppEventType.DASH_VEHICLE,
            AppEventType.FUEL_FILLUP,
            AppEventType.LEDGER_ENTRY_VOIDED,
            AppEventType.MANUAL_DELIVERY,
            AppEventType.MANUAL_DELIVERY_REMOVED,
            AppEventType.DELIVERY_SESSION_ASSIGN,
            AppEventType.OFFER_OUTCOME_CORRECTION,
            AppEventType.RECEIPT_MATCHED,
            AppEventType.RECEIPT_MATCH_UNDONE,
            AppEventType.JOB_RECEIPT_SETTLED,
            AppEventType.JOB_OFFER_PAY_ATTRIBUTED,
            AppEventType.OFFER_TIE_ANSWERED,
            AppEventType.OFFER_TIE_ANSWER_UNDONE,
            AppEventType.SESSION_REPORT_CORRECTION,
            AppEventType.SESSION_MILES_CORRECTION,
        )
    }
}
