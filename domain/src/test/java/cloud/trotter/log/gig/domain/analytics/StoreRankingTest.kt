package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.analytics.StoreRanking.MIN_RANKED_DELIVERIES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1484: stores rank by profit per delivery, and only once they have [MIN_RANKED_DELIVERIES] deliveries. */
class StoreRankingTest {

    private fun card(key: String, net: Double, deliveries: Int, name: String = key) = StoreReportCard(
        storeKey = key,
        platform = "doordash",
        normalizedChain = name.lowercase(),
        chainDisplay = name,
        runningKey = "1",
        address = null,
        locationKnown = true,
        pickups = deliveries,
        deliveries = deliveries,
        gross = net,
        net = net,
        avgDwellMillis = null,
        p50DwellMillis = null,
        p95DwellMillis = null,
        firstSeenAt = 0L,
        lastSeenAt = 0L,
    )

    private fun RankedStores.rankedKeys() = ranked.map { it.storeKey }
    private fun RankedStores.unrankedKeys() = unranked.map { it.storeKey }

    @Test fun `the minimum is five deliveries`() {
        assertEquals(5, MIN_RANKED_DELIVERIES)
    }

    @Test fun `profit per delivery is profit over deliveries`() {
        assertEquals(8.0, StoreRanking.profitPerDelivery(card("a", net = 40.0, deliveries = 5))!!, 1e-9)
    }

    @Test fun `a store with no delivery has no profit per delivery`() {
        assertNull(StoreRanking.profitPerDelivery(card("a", net = 0.0, deliveries = 0)))
    }

    @Test fun `stores rank by profit per delivery, not total profit`() {
        val busy = card("busy", net = 200.0, deliveries = 40) // $5 each
        val good = card("good", net = 60.0, deliveries = 5) // $12 each
        val mid = card("mid", net = 90.0, deliveries = 10) // $9 each
        assertEquals(listOf("good", "mid", "busy"), StoreRanking.byProfitPerDelivery(listOf(busy, good, mid)).rankedKeys())
    }

    @Test fun `five deliveries take a rank, four do not`() {
        val five = card("five", net = 25.0, deliveries = 5)
        val four = card("four", net = 200.0, deliveries = 4)
        val split = StoreRanking.byProfitPerDelivery(listOf(four, five))
        assertEquals(listOf("five"), split.rankedKeys())
        assertEquals(listOf("four"), split.unrankedKeys())
    }

    @Test fun `stores below the minimum stay listed, best per delivery first, with no-delivery stores last`() {
        val lucky = card("lucky", net = 30.0, deliveries = 1) // $30
        val two = card("two", net = 20.0, deliveries = 2) // $10
        val pickupsOnly = card("pickups", net = 0.0, deliveries = 0)
        val ranked = card("ranked", net = 50.0, deliveries = 5)
        val split = StoreRanking.byProfitPerDelivery(listOf(pickupsOnly, two, ranked, lucky))
        assertEquals(listOf("ranked"), split.rankedKeys())
        assertEquals(listOf("lucky", "two", "pickups"), split.unrankedKeys())
    }

    @Test fun `a tie on profit per delivery goes to more deliveries, then to the name`() {
        val fewer = card("fewer", net = 50.0, deliveries = 5, name = "Alpha") // $10
        val more = card("more", net = 100.0, deliveries = 10, name = "Zulu") // $10
        val sameB = card("b", net = 50.0, deliveries = 5, name = "Bravo") // $10, 5 deliveries
        assertEquals(
            listOf("more", "fewer", "b"),
            StoreRanking.byProfitPerDelivery(listOf(sameB, fewer, more)).rankedKeys(),
        )
    }

    @Test fun `the order does not depend on the input order`() {
        val cards = listOf(
            card("a", net = 50.0, deliveries = 5, name = "Same"),
            card("b", net = 50.0, deliveries = 5, name = "Same"),
            card("c", net = 70.0, deliveries = 7),
        )
        assertEquals(
            StoreRanking.byProfitPerDelivery(cards).rankedKeys(),
            StoreRanking.byProfitPerDelivery(cards.reversed()).rankedKeys(),
        )
    }

    @Test fun `zero and negative profit stores rank below profitable ones, the loss last`() {
        val loss = card("loss", net = -15.0, deliveries = 5)
        val zero = card("zero", net = 0.0, deliveries = 6)
        val profit = card("profit", net = 10.0, deliveries = 5)
        assertEquals(listOf("profit", "zero", "loss"), StoreRanking.byProfitPerDelivery(listOf(loss, zero, profit)).rankedKeys())
    }

    @Test fun `the bar scale is the best ranked store's profit per delivery`() {
        val cards = listOf(
            card("ranked", net = 60.0, deliveries = 5), // $12
            card("other", net = 50.0, deliveries = 10), // $5
            card("lucky", net = 40.0, deliveries = 1), // $40, below the minimum
        )
        assertEquals(12.0, StoreRanking.barScale(cards), 1e-9)
    }

    @Test fun `the bar scale is zero with no ranked store or no profit`() {
        assertEquals(0.0, StoreRanking.barScale(emptyList()), 0.0)
        assertEquals(0.0, StoreRanking.barScale(listOf(card("few", net = 40.0, deliveries = 2))), 0.0)
        assertEquals(0.0, StoreRanking.barScale(listOf(card("loss", net = -20.0, deliveries = 5))), 0.0)
    }

    @Test fun `the best ranked store fills the bar and half its figure fills half`() {
        assertEquals(1f, StoreRanking.barFraction(perDelivery = 12.0, scale = 12.0), 1e-4f)
        assertEquals(0.5f, StoreRanking.barFraction(perDelivery = 6.0, scale = 12.0), 1e-4f)
    }

    @Test fun `a store below the minimum that out-earns the scale fills the bar and no further`() {
        assertEquals(1f, StoreRanking.barFraction(perDelivery = 40.0, scale = 12.0), 1e-4f)
    }

    @Test fun `the bar fraction is never negative`() {
        assertEquals(0f, StoreRanking.barFraction(perDelivery = -3.0, scale = 12.0), 0f)
        assertEquals(0f, StoreRanking.barFraction(perDelivery = 0.0, scale = 12.0), 0f)
        assertEquals(0f, StoreRanking.barFraction(perDelivery = null, scale = 12.0), 0f)
        assertEquals(0f, StoreRanking.barFraction(perDelivery = 5.0, scale = 0.0), 0f)
        assertEquals(0f, StoreRanking.barFraction(perDelivery = 5.0, scale = -4.0), 0f)
        val cards = listOf(card("loss", net = -50.0, deliveries = 5), card("profit", net = 25.0, deliveries = 5))
        val scale = StoreRanking.barScale(cards)
        cards.forEach { assertTrue(StoreRanking.barFraction(StoreRanking.profitPerDelivery(it), scale) >= 0f) }
    }
}
