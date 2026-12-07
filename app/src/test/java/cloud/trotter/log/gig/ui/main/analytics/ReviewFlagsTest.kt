package cloud.trotter.log.gig.ui.main.analytics

import cloud.trotter.log.gig.domain.analytics.PeriodEconomics
import cloud.trotter.log.gig.domain.analytics.PeriodTotals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #973 / brief §4.2 — the "Needs a look" card's gating. The stacked amber callouts became rows of
 * one card, and the value of this test is proving that was a **layout** change only: every flag fires
 * on exactly the condition its standalone callout fired on. Compose-free (the copy is a separate
 * concern; only the decision is tested here).
 */
class ReviewFlagsTest {

    private fun economics(
        unattributed: Double = 0.0,
        overAttributed: Double = 0.0,
        noSessionDeliveries: Int = 0,
        noSessionPay: Double = 0.0,
    ) = PeriodEconomics(
        totals = PeriodTotals(deliveries = 4, onlineDuration = 3_600_000L),
        grossEarnings = 100.0,
        netProfit = 70.0,
        unattributedPay = unattributed,
        netPerHour = null,
        netPerMile = null,
        overAttributedPay = overAttributed,
        noSessionPay = noSessionPay,
        noSessionDeliveries = noSessionDeliveries,
    )

    @Test
    fun `a clean window raises nothing — the card renders not at all`() {
        assertEquals(emptyList<ReviewFlags.Flag>(), ReviewFlags.of(economics()))
    }

    @Test
    fun `each signal raises its own flag`() {
        assertEquals(
            listOf(ReviewFlags.Flag.UNATTRIBUTED),
            ReviewFlags.of(economics(unattributed = 12.40)),
        )
        assertEquals(
            listOf(ReviewFlags.Flag.OVER_ATTRIBUTED),
            ReviewFlags.of(economics(overAttributed = 3.10)),
        )
        assertEquals(
            listOf(ReviewFlags.Flag.NO_SESSION),
            ReviewFlags.of(economics(noSessionDeliveries = 2, noSessionPay = 18.0)),
        )
    }

    @Test
    fun `flags list in a fixed order regardless of magnitude`() {
        val flags = ReviewFlags.of(
            economics(unattributed = 1.0, overAttributed = 90.0, noSessionDeliveries = 1, noSessionPay = 5.0),
        )

        assertEquals(
            listOf(
                ReviewFlags.Flag.UNATTRIBUTED,
                ReviewFlags.Flag.OVER_ATTRIBUTED,
                ReviewFlags.Flag.NO_SESSION,
            ),
            flags,
        )
    }

    @Test
    fun `a sub-cent money figure is not a review item`() {
        assertEquals(
            emptyList<ReviewFlags.Flag>(),
            ReviewFlags.of(economics(unattributed = 0.001, overAttributed = 0.001)),
        )
    }

    @Test
    fun `a pay-less orphan delivery still raises the no-session flag`() {
        // Gated on the COUNT, not the pay (#660): a $0.00 orphan is still a categorizable item.
        assertEquals(
            listOf(ReviewFlags.Flag.NO_SESSION),
            ReviewFlags.of(economics(noSessionDeliveries = 1, noSessionPay = 0.0)),
        )
    }
}
