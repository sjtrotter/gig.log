package cloud.trotter.log.gig.ui.main.playbook

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.component.AppChip
import cloud.trotter.log.gig.core.designsystem.text.EMPTY_VALUE
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.StoreRanking
import cloud.trotter.log.gig.domain.analytics.StoreReportCard
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatDuration
import cloud.trotter.log.gig.domain.format.formatShortDate
import cloud.trotter.log.gig.ui.components.HairlineDivider
import cloud.trotter.log.gig.ui.components.NetBar
import cloud.trotter.log.gig.ui.components.PatternsModel
import cloud.trotter.log.gig.ui.components.PatternsModel.LeaderboardSort

/**
 * **Where you earn** (#1024 section C) — the store leaderboard, moved here from the retired Patterns
 * tab (#159 / #979). One row per store: rank, name, area chip, a proportional bar,
 * `N deliveries · usual wait` inline, the profit per delivery figure, and the tap-through chevron.
 *
 * It is the **only** store list in the app: lifetime-scoped, which is the scope the question "where
 * should I go?" actually has. The Plan tab shows the top three by profit per delivery among the stores with
 * [StoreRanking.MIN_RANKED_DELIVERIES] deliveries (#1484), and says the minimum once under its title; "See all stores"
 * opens [StoresScreen], the full list with its sort chips, where the stores below the minimum follow without a rank.
 *
 * Copy that kept its words keeps its `patterns_tab_*` string id — the id is the copy's identity; the per-delivery
 * wording (#1484) took new `stores_*` ids.
 */
@Composable
fun WhereYouEarnCard(cards: List<StoreReportCard>, onSeeAll: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    AppCard(modifier = modifier.fillMaxWidth()) {
        Text(text = stringResource(R.string.stores_title_profit_per_delivery), style = MaterialTheme.typography.labelMedium, color = c.neutral)
        val top = PatternsModel.topStores(cards, TOP_STORES)
        if (top.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            RankedMinimumLabel()
        }
        Spacer(Modifier.height(10.dp))
        when {
            cards.isEmpty() -> EmptyStoresLine(stringResource(R.string.patterns_tab_no_stores))
            // Every store is below the minimum: this line names it, so the label above stays unsaid.
            top.isEmpty() -> EmptyStoresLine(stringResource(R.string.stores_none_ranked_format, StoreRanking.MIN_RANKED_DELIVERIES))
            else -> StoreLeaderboard(cards, top)
        }
        // Any store not shown here, ranked or below the minimum, is one tap deeper.
        if (cards.size > top.size) {
            HairlineDivider()
            PlanLinkLine(
                stringResource(R.string.stores_see_all),
                Modifier
                    .testTag(SEE_ALL_STORES_TAG)
                    .clickable(onClickLabel = stringResource(R.string.stores_see_all), role = Role.Button, onClick = onSeeAll)
                    .padding(vertical = 4.dp),
            )
        }
    }
}

/** A one-line state in place of the rows. */
@Composable
private fun EmptyStoresLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = AppTheme.colors.neutral,
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

/** "Ranked at 5+ deliveries": the minimum, said once by the list it governs. */
@Composable
internal fun RankedMinimumLabel(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.stores_ranked_minimum_format, StoreRanking.MIN_RANKED_DELIVERIES),
        style = MaterialTheme.typography.labelSmall,
        color = AppTheme.colors.neutral,
        modifier = modifier,
    )
}

/**
 * The rows of [lines], in that order, and the detail sheet of the row tapped.
 *
 * The bar's scale ([StoreRanking.barScale]) and the outlier fleet ([PatternsModel.isWaitOutlier]) are computed over
 * the FULL [cards] regardless of which rows show or how they sort, so switching sort chips reorders rows without
 * rescaling or re-flagging them underneath the driver. Selection is a local [rememberSaveable] key (UDF — state
 * down, tap up) and the sheet re-derives from the same list, so a projector re-emit keeps it fresh.
 */
@Composable
internal fun StoreLeaderboard(cards: List<StoreReportCard>, lines: List<PatternsModel.LeaderboardLine>) {
    var selectedStoreKey by rememberSaveable { mutableStateOf<String?>(null) }

    // If the selected store leaves the list (e.g. a projector refold re-keys it), clear the selection
    // explicitly — a stale key lingering in rememberSaveable could silently re-open the sheet if that
    // key ever reappeared.
    LaunchedEffect(cards, selectedStoreKey) {
        if (selectedStoreKey != null && cards.none { it.storeKey == selectedStoreKey }) {
            selectedStoreKey = null
        }
    }

    val barScale = StoreRanking.barScale(cards)
    lines.forEachIndexed { index, line ->
        if (index > 0) Spacer(Modifier.height(14.dp))
        LeaderboardRow(
            rank = line.rank,
            card = line.card,
            barScale = barScale,
            outlier = PatternsModel.isWaitOutlier(cards, line.card),
            onClick = { selectedStoreKey = line.card.storeKey },
        )
    }

    // The selected store is looked up from the live list by key, so the sheet re-derives on re-emit;
    // a vanished store is explicitly cleared above. Dismiss = swipe/scrim (M3 default).
    selectedStoreKey?.let { key ->
        cards.firstOrNull { it.storeKey == key }?.let { card ->
            StoreDetailSheet(card = card, onDismiss = { selectedStoreKey = null })
        }
    }
}

/**
 * Declares the stores as lifetime **on purpose** (#979): they read the driver's whole record and are not a view of
 * any selected period. Stating it is what keeps "why didn't this change?" from reading as a bug.
 */
@Composable
fun AllTimeBadge(modifier: Modifier = Modifier) {
    AppChip(text = stringResource(R.string.patterns_tab_all_time_badge), modifier = modifier)
}

/**
 * The Stores screen's line above the rows: the minimum on the left when [showMinimum] (the profit sort), and on the
 * right, under every sort, the figure column's label, the chip's own "Profit/delivery" string, ending where the
 * figures end (before the chevron). Under By wait or Recent a bare dollar figure would otherwise read as total profit.
 */
@Composable
internal fun StoresListHeader(showMinimum: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (showMinimum) RankedMinimumLabel(Modifier.weight(1f)) else Spacer(Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        Text(
            text = stringResource(R.string.stores_sort_profit_per_delivery),
            style = MaterialTheme.typography.labelSmall,
            color = AppTheme.colors.neutral,
        )
        Spacer(Modifier.width(CHEVRON_GAP + CHEVRON_SIZE))
    }
}

/** The row's tap-through chevron and its gap from the figure; the header's figure label ends where they start. */
private val CHEVRON_SIZE = 20.dp
private val CHEVRON_GAP = 4.dp

/** The rank column's width; a row without a rank keeps it blank so the names line up. */
private val RANK_WIDTH = 30.dp

/** The Plan tab shows this many stores; the rest are one tap deeper. */
private const val TOP_STORES = 3

/** The See all stores row's test tag. */
internal const val SEE_ALL_STORES_TAG = "plan-see-all-stores"

/** The leaderboard sort chips paired with their resolved label (#428 Half A) — selection stays keyed
 *  off the enum, never the resolved string. */
internal data class LeaderboardSortOption(val sort: LeaderboardSort, val label: String)

@Composable
internal fun leaderboardSortOptions(): List<LeaderboardSortOption> = listOf(
    LeaderboardSortOption(LeaderboardSort.PROFIT_PER_DELIVERY, stringResource(R.string.stores_sort_profit_per_delivery)),
    LeaderboardSortOption(LeaderboardSort.WAIT, stringResource(R.string.patterns_tab_leaderboard_sort_wait)),
    LeaderboardSortOption(LeaderboardSort.RECENT, stringResource(R.string.patterns_tab_leaderboard_sort_recent)),
)

/**
 * One leaderboard row (#979): rank digit (blank for a store below the minimum, #1484), store name + area chip, a
 * proportional bar scaled to [barScale] (the best ranked store's profit per delivery), `N deliveries · usual wait`
 * inline (the wait figure ambers when [outlier]), the profit per delivery figure, and the tap-through chevron. The
 * detail sheet keeps the totals.
 */
@Composable
private fun LeaderboardRow(rank: Int?, card: StoreReportCard, barScale: Double, outlier: Boolean, onClick: () -> Unit) {
    val c = AppTheme.colors
    val detailsLabel = stringResource(R.string.patterns_tab_store_details_cd, card.chainDisplay)
    val perDelivery = StoreRanking.profitPerDelivery(card)
    val figureColor = when {
        perDelivery == null -> c.neutral
        perDelivery >= 0.0 -> c.good
        else -> c.bad
    }
    // A store under the minimum is not on the ranking's scale: its bar stays empty under every sort, so a lucky
    // few-delivery store never draws fuller than the ranked #1.
    val fraction = if (StoreRanking.isRanked(card)) StoreRanking.barFraction(perDelivery, barScale) else 0f

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = detailsLabel, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (rank != null) {
            Text(
                text = stringResource(R.string.patterns_tab_leaderboard_rank_format, rank),
                style = AppTheme.num.smNum,
                color = c.neutral,
                modifier = Modifier.width(RANK_WIDTH),
            )
        } else {
            Spacer(Modifier.width(RANK_WIDTH))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = card.chainDisplay,
                    style = MaterialTheme.typography.bodyLarge,
                    color = c.text,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                StoreLocationChip(card)
            }
            Spacer(Modifier.height(6.dp))
            // Proportional bar — fraction of the best ranked store, so it stays a stable scale across sort
            // chips. The render itself is the shared [NetBar] (#1024 part 2 review F7): the Money
            // tab's by-platform row draws the identical bar, and two hand-copied Boxes are one
            // edit away from disagreeing.
            NetBar(fraction = fraction, color = figureColor)
            Spacer(Modifier.height(6.dp))
            val deliveriesWord = if (card.deliveries == 1) {
                stringResource(R.string.time_tab_delivery_singular)
            } else {
                stringResource(R.string.time_tab_delivery_plural)
            }
            Row {
                Text(
                    text = "${Formats.commaInt(card.deliveries)} $deliveriesWord · ",
                    style = MaterialTheme.typography.bodySmall,
                    color = c.neutral,
                )
                Text(
                    text = card.p50DwellMillis?.let { "${formatDuration(it)} ${stringResource(R.string.patterns_tab_leaderboard_wait_suffix)}" }
                        ?: stringResource(R.string.patterns_tab_leaderboard_no_wait),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (outlier) c.warn else c.neutral,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = perDelivery?.let(Formats::money) ?: EMPTY_VALUE,
            style = AppTheme.num.smNum,
            color = figureColor,
        )
        Spacer(Modifier.width(CHEVRON_GAP))
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = c.neutral,
            modifier = Modifier.size(CHEVRON_SIZE),
        )
    }
}

/**
 * The full-detail bottom sheet (#765) for one store: totals grid (pickups/deliveries/gross/net), the
 * dwell distribution where precision is welcome — labeled dasher-first with the stat term secondary
 * ("Usual wait (median)", "Longest waits (p95)") — and the visited-range line. Pure data in, one
 * `onDismiss` lambda out (UDF).
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun StoreDetailSheet(card: StoreReportCard, onDismiss: () -> Unit) {
    val c = AppTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = card.chainDisplay,
                    style = MaterialTheme.typography.titleLarge,
                    color = c.text,
                    modifier = Modifier.weight(1f),
                )
                StoreLocationChip(card)
            }
            card.address?.let {
                Text(text = it, style = MaterialTheme.typography.bodyMedium, color = c.neutral)
            }

            HorizontalDivider(color = c.line)

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                StoreStat(stringResource(R.string.patterns_tab_store_pickups_label), Formats.commaInt(card.pickups))
                StoreStat(stringResource(R.string.patterns_tab_store_deliveries_label), Formats.commaInt(card.deliveries))
                StoreStat(stringResource(R.string.patterns_tab_store_gross_label), Formats.money(card.gross))
                StoreStat(
                    stringResource(R.string.patterns_tab_store_net_label),
                    Formats.money(card.net),
                    valueColor = if (card.net >= 0.0) c.good else c.bad,
                )
            }

            HorizontalDivider(color = c.line)

            Text(
                text = stringResource(R.string.patterns_tab_store_detail_wait_title),
                style = MaterialTheme.typography.labelMedium,
                color = c.neutral,
            )
            if (card.avgDwellMillis == null) {
                Text(
                    text = stringResource(R.string.patterns_tab_store_dwell_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.neutral,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DetailStatRow(
                        stringResource(R.string.patterns_tab_store_detail_median),
                        card.p50DwellMillis?.let { formatDuration(it) },
                    )
                    DetailStatRow(
                        stringResource(R.string.patterns_tab_store_detail_p95),
                        card.p95DwellMillis?.let { formatDuration(it) },
                    )
                    DetailStatRow(
                        stringResource(R.string.patterns_tab_store_detail_avg),
                        formatDuration(card.avgDwellMillis!!.toLong()),
                    )
                }
                // F6: a chain-only ("location unknown") entity blends multiple physical stores.
                if (!card.locationKnown) {
                    Text(
                        text = stringResource(R.string.patterns_tab_stats_partial, card.chainDisplay),
                        style = MaterialTheme.typography.labelSmall,
                        color = c.warn,
                    )
                }
            }

            HorizontalDivider(color = c.line)

            Text(
                text = stringResource(
                    R.string.patterns_tab_store_seen_format,
                    formatShortDate(card.firstSeenAt),
                    formatShortDate(card.lastSeenAt),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = c.neutral,
            )
        }
    }
}

/** The store location chip: the #773 street line for an address-derived key, else the running key,
 *  else a "location unknown" warn chip. Shared by the row face and the detail sheet. */
@Composable
private fun StoreLocationChip(card: StoreReportCard) {
    val c = AppTheme.colors
    val runningKey = card.runningKey
    if (card.locationKnown && runningKey != null) {
        // #773: an address-derived key (`@12125`) is a provenance marker, not a label — show the
        // street line of the store address instead of the raw `@number`.
        val chipText = if (runningKey.startsWith("@")) {
            card.address?.substringBefore(",")?.trim()?.takeIf { it.isNotEmpty() } ?: runningKey
        } else {
            runningKey
        }
        AppChip(text = chipText, uppercase = false)
    } else {
        AppChip(
            text = stringResource(R.string.patterns_tab_location_unknown),
            color = c.warn,
            container = c.warnBg,
            uppercase = false,
        )
    }
}

/** A compact label-over-value stat cell for the detail sheet's totals grid. */
@Composable
private fun StoreStat(label: String, value: String, valueColor: Color = AppTheme.colors.text) {
    Column {
        Text(text = label.uppercase(), style = AppTheme.num.chip, color = AppTheme.colors.neutral)
        Text(text = value, style = AppTheme.num.smNum, color = valueColor, textAlign = TextAlign.Start)
    }
}

/** A label ↔ value row for the detail sheet's dwell distribution (dasher-friendly label left, stat right). */
@Composable
private fun DetailStatRow(label: String, value: String?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = AppTheme.colors.text2,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value ?: EMPTY_VALUE,
            style = AppTheme.num.smNum,
            color = AppTheme.colors.text,
        )
    }
}
