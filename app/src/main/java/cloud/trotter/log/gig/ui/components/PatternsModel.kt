package cloud.trotter.log.gig.ui.components

import cloud.trotter.log.gig.domain.analytics.StoreRanking
import cloud.trotter.log.gig.domain.analytics.StoreReportCard

/**
 * Pure, Compose-free logic for the #979 store leaderboard (redesign stage 5/7, brief §6). The profit ranking itself
 * (profit per delivery, the minimum, the bar scale) is `:domain`'s [StoreRanking] (#1484); this object numbers the rows
 * and owns the other sorts and the wait outlier. The heatmap Rate/Hours mode it also held went with the Plan tab's
 * heatmap card (#1513). Compose-free on purpose (the `WindowLabel` precedent) — the interesting part is
 * sort/threshold reasoning, and it should be provable without rendering.
 *
 * **Placement (#1024 review F7):** it lived in `ui/main/analytics/` for the Patterns tab, which #1024
 * retired. With zero consumers left in that package, leaving it there would have made a deleted tab's
 * folder the home of the Playbook's core render — so it moved to the shared components package
 * alongside [HeatmapGrid] and `DisclosureRow`. Its consumers are now `WhereYouEarnCard` and `StoresScreen`
 * (Plan).
 *
 * The **name** deliberately did not change: it is the #979 model as filed, referenced by that issue and
 * its review. A rename would trade a searchable history for a tidier label.
 */
object PatternsModel {

    // ── Store leaderboard ───────────────────────────────────────────────

    /** Sort chips (brief §6): By profit per delivery ([StoreRanking], #1484), By wait (shortest usual wait first — a
     *  leaderboard's rank 1 is the best-performing row under whichever criterion is selected), Recent (most recently
     *  visited first — the repository's own existing `ORDER BY lastSeenAt DESC`). */
    enum class LeaderboardSort { PROFIT_PER_DELIVERY, WAIT, RECENT }

    /** One leaderboard row: the store and its rank, or a null [rank] for a store below
     *  [StoreRanking.MIN_RANKED_DELIVERIES] under the profit sort. */
    data class LeaderboardLine(val card: StoreReportCard, val rank: Int?)

    /**
     * [cards] as leaderboard rows under [sort]. Profit per delivery is [StoreRanking.byProfitPerDelivery]: the ranked
     * stores numbered from 1, then the stores below the minimum without a number. By wait and Recent number every
     * store. A store with no usual-wait sample (no pickup dwell recorded yet) sorts to the BOTTOM of a By-wait
     * ranking — an absent measurement is not a fast time, and floating it to the top would misreport a data gap as a
     * win. Ties break on [StoreReportCard.chainDisplay] so the order is deterministic (never a re-shuffle on re-emit).
     */
    fun leaderboard(cards: List<StoreReportCard>, sort: LeaderboardSort): List<LeaderboardLine> =
        when (sort) {
            LeaderboardSort.PROFIT_PER_DELIVERY -> {
                val split = StoreRanking.byProfitPerDelivery(cards)
                numbered(split.ranked) + split.unranked.map { LeaderboardLine(it, rank = null) }
            }
            LeaderboardSort.WAIT -> numbered(
                cards.sortedWith(compareBy<StoreReportCard> { it.p50DwellMillis ?: Long.MAX_VALUE }.thenBy { it.chainDisplay }),
            )
            LeaderboardSort.RECENT -> numbered(
                cards.sortedWith(compareByDescending<StoreReportCard> { it.lastSeenAt }.thenBy { it.chainDisplay }),
            )
        }

    /** The Plan tab's top [count] stores: the first ranked stores by profit per delivery. Stores below the minimum
     *  never appear here; the Stores screen lists them. */
    fun topStores(cards: List<StoreReportCard>, count: Int): List<LeaderboardLine> =
        numbered(StoreRanking.byProfitPerDelivery(cards).ranked.take(count))

    private fun numbered(cards: List<StoreReportCard>): List<LeaderboardLine> =
        cards.mapIndexed { index, card -> LeaderboardLine(card, rank = index + 1) }

    /**
     * Below this many stores carrying a real usual-wait sample, "outlier" has no honest fleet to
     * compare against (§9 thin-data honesty) — every wait renders un-amber'd rather than the fleet
     * median itself being a near-meaningless 1- or 2-store figure.
     */
    const val MIN_FLEET_SAMPLE_FOR_OUTLIER = 3

    /**
     * A store's usual wait counts as an outlier once it's at least this many times the FLEET median
     * usual wait (computed across every store currently on the leaderboard with a real sample) —
     * "notably slower than everywhere else you go," never an absolute clock-time judgment. 1.5× is a
     * documented, deliberately-chosen threshold — there is no existing outlier convention anywhere
     * else in the codebase to anchor to; retune here if the field data proves it too noisy/quiet.
     */
    const val OUTLIER_MULTIPLIER = 1.5

    /**
     * True when [card]'s own [StoreReportCard.p50DwellMillis] is an outlier against the fleet median
     * of every OTHER sampled wait in [cards] (see [MIN_FLEET_SAMPLE_FOR_OUTLIER] / [OUTLIER_MULTIPLIER]
     * for the honesty floor + the chosen threshold). A store with no wait sample of its own is never an
     * outlier (nothing to flag).
     */
    fun isWaitOutlier(cards: List<StoreReportCard>, card: StoreReportCard): Boolean {
        val wait = card.p50DwellMillis ?: return false
        val samples = cards.mapNotNull { it.p50DwellMillis }
        if (samples.size < MIN_FLEET_SAMPLE_FOR_OUTLIER) return false
        val fleetMedian = medianOf(samples)
        if (fleetMedian <= 0L) return false
        return wait >= fleetMedian * OUTLIER_MULTIPLIER
    }

    private fun medianOf(values: List<Long>): Long {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2 else sorted[mid]
    }
}
