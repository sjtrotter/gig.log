package cloud.trotter.log.gig.domain.analytics

/**
 * The store list's profit ranking (#1484): stores rank by **profit per delivery** (a store's lifetime profit divided by
 * its deliveries), and a store takes a rank only once it has [MIN_RANKED_DELIVERIES] deliveries, so one good trip
 * cannot put a store at the top.
 *
 * The one owner of the per-delivery figure, the ranked/unranked split and the bar scale (Principle 5): the Plan tab's
 * top three and the Stores screen's profit sort both read [byProfitPerDelivery], and every row's figure and bar read
 * [profitPerDelivery] and [barFraction], so what a row shows is what the list ranks by.
 *
 * **Order.** Profit per delivery, best first; a tie goes to the store with more deliveries (more evidence behind the
 * same figure), then by name, then by store key, so a re-emit never reshuffles the list. Stores below the minimum
 * follow the ranked ones in the same order, without a rank; nothing is dropped. A store with no delivery (pickups
 * only) has no per-delivery figure and sorts last.
 *
 * Pure: lifetime cards in, lists out.
 */
object StoreRanking {

    /** A store needs this many deliveries before it takes a rank. */
    const val MIN_RANKED_DELIVERIES = 5

    /** [card]'s profit per delivery, or null when it has no delivery to divide by. */
    fun profitPerDelivery(card: StoreReportCard): Double? =
        if (card.deliveries > 0) card.net / card.deliveries else null

    /** True when [card] has enough deliveries to take a rank. */
    fun isRanked(card: StoreReportCard): Boolean = card.deliveries >= MIN_RANKED_DELIVERIES

    /** [cards] split into the ranked stores, best first, and the stores below the minimum, in the same order. */
    fun byProfitPerDelivery(cards: List<StoreReportCard>): RankedStores {
        val (ranked, unranked) = cards.sortedWith(ORDER).partition(::isRanked)
        return RankedStores(ranked = ranked, unranked = unranked)
    }

    /**
     * The bar's full length: the best ranked store's profit per delivery. Held fixed whatever the selected sort, so
     * switching sorts never rescales the bars. Zero when no store is ranked or none made a profit.
     */
    fun barScale(cards: List<StoreReportCard>): Double =
        cards.filter(::isRanked).mapNotNull(::profitPerDelivery).maxOrNull()?.coerceAtLeast(0.0) ?: 0.0

    /**
     * How far a row's bar fills against [scale], in `0..1`. A zero, negative or missing [perDelivery], or a
     * non-positive [scale], draws an empty bar, never a negative one; the row's figure still shows the real number.
     * A store below the minimum that out-earns the best ranked store fills the bar and no further.
     */
    fun barFraction(perDelivery: Double?, scale: Double): Float {
        if (perDelivery == null || perDelivery <= 0.0 || scale <= 0.0) return 0f
        return (perDelivery / scale).toFloat().coerceIn(0f, 1f)
    }

    /** Best per delivery first (a missing figure last), then more deliveries, then name, then store key. */
    private val ORDER: Comparator<StoreReportCard> =
        compareByDescending<StoreReportCard> { profitPerDelivery(it) }
            .thenByDescending { it.deliveries }
            .thenBy { it.chainDisplay }
            .thenBy { it.storeKey }
}

/** [StoreRanking.byProfitPerDelivery]'s result: [ranked] take ranks 1, 2, 3...; [unranked] show without one. */
data class RankedStores(
    val ranked: List<StoreReportCard>,
    val unranked: List<StoreReportCard>,
)
