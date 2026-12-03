package cloud.trotter.log.gig.domain.analytics.timeline

import cloud.trotter.log.gig.domain.analytics.DeliveryRecord
import cloud.trotter.log.gig.domain.analytics.OfferOutcome
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.analytics.receipts.ActiveMatchRow
import cloud.trotter.log.gig.domain.analytics.receipts.PlannedRow
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchRole
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.OfferScope
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1606: [OfferTie], the one owner of a tie's candidates, its answer, the pay preview and what an undo takes back. */
class OfferTieTest {

    private fun offer(
        seq: Long,
        outcome: OfferOutcome,
        at: Long = seq * 100,
        pay: Double? = 8.01,
        tied: List<String> = listOf("J1"),
        linked: String? = null,
        scope: OfferScope = OfferScope.STANDALONE,
        basis: OfferQuoteBasis = OfferQuoteBasis.TOTAL,
    ) = TimelineOffer(seq, "h$seq", outcome, at, pay, 3.0, "Store A", scope, basis, linked, ambiguousJobIds = tied)

    private fun row(
        seq: Long,
        job: String = "J1",
        pay: Double? = null,
        basis: String = PayBasis.NONE,
        adjustedAt: Long? = null,
        hashes: List<String> = emptyList(),
    ) = DeliveryRecord(
        eventSequenceId = seq, sessionId = "S1", platform = Platform.DoorDash, jobId = job, taskId = "t$seq",
        storeName = "Store A", completedAt = seq * 100, realizedPay = pay, payBasis = basis, netProfit = null,
        realizedMiles = 2.0, realizedMinutes = 10.0, tip = null, basePay = null, driverAdjustedAt = adjustedAt,
        jobOfferHashes = hashes,
    )

    @Test fun `candidates are the open offers that tied on the job, most recent first, a demoted decline included`() { // non-vacuous
        val offers = listOf(
            offer(3, OfferOutcome.NOT_TAKEN, at = 300),
            offer(4, OfferOutcome.DECLINED, at = 500),
            offer(5, OfferOutcome.NOT_TAKEN, at = 400),
            offer(6, OfferOutcome.NOT_TAKEN, tied = listOf("J2")),
            offer(7, OfferOutcome.ACCEPTED, linked = "J5"),
            offer(8, OfferOutcome.DECLINED, tied = emptyList()),
        )
        assertEquals(listOf(4L, 5L, 3L), OfferTie.candidates("J1", offers).map { it.eventSequenceId })
    }

    @Test fun `an offer an answer accepted and linked to the job it tied on answers it, no other`() {
        fun answered(linked: String, tied: List<String> = listOf("J1"), source: OfferOutcome? = OfferOutcome.NOT_TAKEN) =
            offer(3, OfferOutcome.ACCEPTED, linked = linked, tied = tied).copy(sourceOutcome = source)
        assertTrue(OfferTie.answers("J1", answered("J1")))
        assertTrue("a demoted decline", OfferTie.answers("J1", answered("J1", source = OfferOutcome.DECLINED)))
        assertFalse(OfferTie.answers("J1", answered("J5")))
        assertFalse(OfferTie.answers("J1", offer(3, OfferOutcome.NOT_TAKEN).copy(sourceOutcome = OfferOutcome.NOT_TAKEN)))
        assertFalse(OfferTie.answers("J1", answered("J1", tied = listOf("J2"))))
        // An offer the pool accepted keeps its tie list; a link to the job it tied on is no answer (#1606 review).
        assertFalse(OfferTie.answers("J1", answered("J1", source = OfferOutcome.ACCEPTED)))
        assertFalse("provenance not read", OfferTie.answers("J1", answered("J1", source = null)))
    }

    @Test fun `a two-drop job with no pay takes the offer's pay split evenly, first row the odd cent`() { // non-vacuous
        val rows = listOf(row(20), row(10), row(30, job = "J2", pay = 5.0, basis = PayBasis.DROP_SHARE))
        val plan = OfferTie.plan("J1", offer(3, OfferOutcome.NOT_TAKEN), rows, emptyList())
        assertEquals(
            listOf(PlannedRow(10, null, PayBasis.NONE, 401), PlannedRow(20, null, PayBasis.NONE, 400)),
            plan.estimated,
        )
        assertEquals(500L, plan.shiftPayBeforeCents)
        assertEquals(1301L, plan.shiftPayAfterCents)
        assertEquals(3L, plan.offerEventSequenceId)
    }

    @Test fun `a job with receipt pay keeps it and the preview says so`() { // non-vacuous
        val rows = listOf(row(10, pay = 12.0, basis = PayBasis.RECEIPT_TOTAL), row(20))
        val plan = OfferTie.plan("J1", offer(3, OfferOutcome.NOT_TAKEN), rows, emptyList())
        assertTrue(plan.estimated.isEmpty())
        assertEquals(1200L, plan.shiftPayBeforeCents)
        assertEquals(1200L, plan.shiftPayAfterCents)
    }

    @Test fun `a dasher-owned row, a matched row, an offer of the job's own or an add-on quote keeps every row`() {
        val o = offer(3, OfferOutcome.NOT_TAKEN)
        assertTrue(OfferTie.plan("J1", o, listOf(row(10), row(20, adjustedAt = 5)), emptyList()).estimated.isEmpty())
        val named = listOf(ActiveMatchRow("m", "e", 20, ReceiptMatchRole.CLEARED, null, 5))
        assertTrue(OfferTie.plan("J1", o, listOf(row(10), row(20)), named).estimated.isEmpty())
        assertTrue(OfferTie.plan("J1", o, listOf(row(10, hashes = listOf("h9"))), emptyList()).estimated.isEmpty())
        val addOn = offer(3, OfferOutcome.NOT_TAKEN, scope = OfferScope.ADD_ON)
        assertTrue(OfferTie.plan("J1", addOn, listOf(row(10)), emptyList()).estimated.isEmpty())
        val incremental = offer(3, OfferOutcome.NOT_TAKEN, basis = OfferQuoteBasis.INCREMENTAL)
        assertTrue(OfferTie.plan("J1", incremental, listOf(row(10)), emptyList()).estimated.isEmpty())
        assertTrue(OfferTie.plan("J1", offer(3, OfferOutcome.NOT_TAKEN, pay = null), listOf(row(10)), emptyList()).estimated.isEmpty())
    }

    @Test fun `an undo takes back the job's estimates the dasher left alone, and waits while a match names the job`() {
        val rows = listOf(
            row(10, pay = 4.01, basis = PayBasis.OFFER_PAY),
            row(20, pay = 9.0, basis = PayBasis.OFFER_PAY, adjustedAt = 7),
            row(30, pay = 6.0, basis = PayBasis.USER_CORRECTED, adjustedAt = 8),
            row(40, job = "J2", pay = 3.0, basis = PayBasis.OFFER_PAY),
        )
        assertEquals(listOf(10L), OfferTie.estimates("J1", rows, emptyList()).map { it.eventSequenceId })
        assertFalse(OfferTie.undoBlocked("J1", rows, emptyList()))
        val match = listOf(ActiveMatchRow("m", "e", 10, ReceiptMatchRole.COVERED, 401, 5))
        assertTrue(OfferTie.undoBlocked("J1", rows, match))
        assertFalse(OfferTie.undoBlocked("J2", rows, match))
        assertTrue("a job with an offer of its own had no estimate from an answer",
            OfferTie.estimates("J1", listOf(row(10, pay = 4.0, basis = PayBasis.OFFER_PAY, hashes = listOf("h9"))), emptyList()).isEmpty())
    }
}
