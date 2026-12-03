package cloud.trotter.log.gig.ui.components

import cloud.trotter.log.gig.domain.analytics.StoreReportCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #979 — the store leaderboard's sort orders and rank numbers (the profit ranking itself is
 * `StoreRankingTest`, #1484) and the wait-outlier predicate. Compose-free, per the [WindowLabel] precedent: the
 * interesting part is sort/threshold reasoning, and it should be provable without rendering.
 */
class PatternsModelTest {

    private fun card(
        storeKey: String,
        chainDisplay: String = storeKey,
        net: Double = 0.0,
        p50DwellMillis: Long? = null,
        lastSeenAt: Long = 0L,
        deliveries: Int = 1,
    ) = StoreReportCard(
        storeKey = storeKey,
        platform = "doordash",
        normalizedChain = chainDisplay,
        chainDisplay = chainDisplay,
        runningKey = "1",
        address = null,
        locationKnown = true,
        pickups = deliveries,
        deliveries = deliveries,
        gross = net,
        net = net,
        avgDwellMillis = p50DwellMillis?.toDouble(),
        p50DwellMillis = p50DwellMillis,
        p95DwellMillis = p50DwellMillis,
        firstSeenAt = 0L,
        lastSeenAt = lastSeenAt,
    )

    // ── leaderboard / topStores ─────────────────────────────────────────

    private fun List<PatternsModel.LeaderboardLine>.keys() = map { it.card.storeKey }
    private fun List<PatternsModel.LeaderboardLine>.ranks() = map { it.rank }

    @Test fun `PROFIT_PER_DELIVERY ranks by profit per delivery, not total profit`() {
        val cards = listOf(
            card("busy", net = 200.0, deliveries = 40), // $5 each
            card("good", net = 60.0, deliveries = 5), // $12 each
            card("mid", net = 90.0, deliveries = 10), // $9 each
        )
        val lines = PatternsModel.leaderboard(cards, PatternsModel.LeaderboardSort.PROFIT_PER_DELIVERY)
        assertEquals(listOf("good", "mid", "busy"), lines.keys())
        assertEquals(listOf(1, 2, 3), lines.ranks())
    }

    @Test fun `PROFIT_PER_DELIVERY lists stores below the minimum after the ranked ones, without a rank`() {
        val cards = listOf(
            card("lucky", net = 40.0, deliveries = 1), // $40 on one trip
            card("ranked", net = 50.0, deliveries = 5),
            card("four", net = 32.0, deliveries = 4),
        )
        val lines = PatternsModel.leaderboard(cards, PatternsModel.LeaderboardSort.PROFIT_PER_DELIVERY)
        assertEquals(listOf("ranked", "lucky", "four"), lines.keys())
        assertEquals(listOf(1, null, null), lines.ranks())
    }

    @Test fun `the top stores take only ranked stores`() {
        val cards = listOf(
            card("lucky", net = 40.0, deliveries = 1),
            card("a", net = 60.0, deliveries = 5),
            card("b", net = 50.0, deliveries = 5),
            card("c", net = 40.0, deliveries = 5),
            card("d", net = 30.0, deliveries = 5),
        )
        val top = PatternsModel.topStores(cards, 3)
        assertEquals(listOf("a", "b", "c"), top.keys())
        assertEquals(listOf(1, 2, 3), top.ranks())
    }

    @Test fun `with no store at the minimum the top stores are empty`() {
        val cards = listOf(card("a", net = 40.0, deliveries = 4), card("b", net = 10.0, deliveries = 1))
        assertTrue(PatternsModel.topStores(cards, 3).isEmpty())
    }

    @Test fun `WAIT sorts shortest usual wait first`() {
        val cards = listOf(
            card("slow", p50DwellMillis = 900_000L),
            card("fast", p50DwellMillis = 60_000L),
            card("mid", p50DwellMillis = 300_000L),
        )
        val lines = PatternsModel.leaderboard(cards, PatternsModel.LeaderboardSort.WAIT)
        assertEquals(listOf("fast", "mid", "slow"), lines.keys())
        assertEquals(listOf(1, 2, 3), lines.ranks())
    }

    @Test fun `WAIT sorts a store with no wait sample to the bottom`() {
        val cards = listOf(
            card("unsampled", p50DwellMillis = null),
            card("sampled", p50DwellMillis = 60_000L),
        )
        val lines = PatternsModel.leaderboard(cards, PatternsModel.LeaderboardSort.WAIT)
        assertEquals(listOf("sampled", "unsampled"), lines.keys())
    }

    @Test fun `RECENT sorts most recently seen first and numbers every store`() {
        val cards = listOf(
            card("old", lastSeenAt = 100L),
            card("new", lastSeenAt = 300L, deliveries = 1),
            card("mid", lastSeenAt = 200L),
        )
        val lines = PatternsModel.leaderboard(cards, PatternsModel.LeaderboardSort.RECENT)
        assertEquals(listOf("new", "mid", "old"), lines.keys())
        assertEquals(listOf(1, 2, 3), lines.ranks())
    }

    // ── isWaitOutlier ───────────────────────────────────────────────────

    @Test fun `a store far above the fleet median wait is flagged an outlier`() {
        val cards = listOf(
            card("a", p50DwellMillis = 300_000L), // 5 min
            card("b", p50DwellMillis = 320_000L),
            card("slow", p50DwellMillis = 900_000L), // 15 min — 3x the ~5min median
        )
        val slow = cards.first { it.storeKey == "slow" }
        assertTrue(PatternsModel.isWaitOutlier(cards, slow))
    }

    @Test fun `a store near the fleet median is not an outlier`() {
        val cards = listOf(
            card("a", p50DwellMillis = 300_000L),
            card("b", p50DwellMillis = 320_000L),
            card("c", p50DwellMillis = 310_000L),
        )
        val c = cards.first { it.storeKey == "c" }
        assertFalse(PatternsModel.isWaitOutlier(cards, c))
    }

    @Test fun `below the minimum fleet sample, nothing is flagged an outlier`() {
        // Only 2 stores carry a wait sample — below MIN_FLEET_SAMPLE_FOR_OUTLIER (3), so even a huge
        // gap must not be called out (thin-data honesty, §9).
        val cards = listOf(card("a", p50DwellMillis = 60_000L), card("slow", p50DwellMillis = 3_600_000L))
        val slow = cards.first { it.storeKey == "slow" }
        assertFalse(PatternsModel.isWaitOutlier(cards, slow))
    }

    @Test fun `a store with no wait sample of its own is never an outlier`() {
        val cards = listOf(
            card("a", p50DwellMillis = 60_000L),
            card("b", p50DwellMillis = 65_000L),
            card("none", p50DwellMillis = null),
        )
        val none = cards.first { it.storeKey == "none" }
        assertFalse(PatternsModel.isWaitOutlier(cards, none))
    }

    @Test fun `exactly at the multiplier threshold counts as an outlier`() {
        // fleet median with an odd sample count 300_000/300_000/300_000 -> median 300_000; 1.5x = 450_000.
        val cards = listOf(
            card("a", p50DwellMillis = 300_000L),
            card("b", p50DwellMillis = 300_000L),
            card("edge", p50DwellMillis = 450_000L),
        )
        val edge = cards.first { it.storeKey == "edge" }
        assertTrue(PatternsModel.isWaitOutlier(cards, edge))
    }
}
