package cloud.trotter.log.gig.ui.main.ratings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.component.AppGaugeRing
import cloud.trotter.log.gig.core.designsystem.component.AppStatTile
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.core.designsystem.time.rememberNow
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatMonthDay
import cloud.trotter.log.gig.domain.format.formatMonthDayYear
import java.time.ZoneId

/**
 * Ratings screen (#316) — binds the focused platform's `RatingsSnapshot` (already
 * in app state) via [RatingsViewModel]. Headline standing rates render as
 * [AppGaugeRing]s; acceptance / delivery counts / shopping-quality render as
 * [AppStatTile]s. Numbers only — no store/customer text (Principle 7).
 */
@Composable
fun RatingsScreen(
    onBack: () -> Unit,
    viewModel: RatingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RatingsContent(state, onBack)
}

/** The stateless screen body, so a Compose test renders it from a [RatingsUiState] without Hilt. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RatingsContent(state: RatingsUiState, onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ratings_screen_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_content_desc_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        if (!state.hasData) {
            RatingsEmpty(
                platformName = state.platformName,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(24.dp),
            )
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                state.platformName?.let {
                    Text(it, style = AppTheme.num.lgNum, color = AppTheme.colors.text)
                }
                state.capturedAt?.let { ReadAgeLine(it, state.platformName) }
            }

            PointsRatingFacts(state)

            HeadlineGauges(state)

            StandingTiles(state)

            if (state.hasShoppingQuality) {
                Text(
                    stringResource(R.string.ratings_screen_shopping_quality_header),
                    style = MaterialTheme.typography.titleSmall,
                    color = AppTheme.colors.text2,
                )
                ShoppingQualityTiles(state)
            }
        }
    }
}

/**
 * When the ratings were read (#1509): "Read today", "Read 3 days ago", then the date in the warning colour with a
 * refresh hint once the reading is [STALE_AFTER_DAYS] calendar days old. Ticks by the minute from [rememberNow], so a
 * reading left open past midnight turns a day older on screen.
 */
@Composable
private fun ReadAgeLine(capturedAt: Long, platformName: String?) {
    val now by rememberNow(tickMs = 60_000L)
    val age = readAge(capturedAt, now, ZoneId.systemDefault())
    val text = when (age) {
        ReadAge.Today -> stringResource(R.string.ratings_screen_read_today)
        is ReadAge.DaysAgo -> pluralStringResource(R.plurals.ratings_screen_read_days_ago, age.days, age.days)
        is ReadAge.Stale -> stringResource(
            R.string.ratings_screen_read_on_format,
            if (age.otherYear) formatMonthDayYear(age.date) else formatMonthDay(age.date),
        )
    }
    val stale = age is ReadAge.Stale
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (stale) AppTheme.colors.warn else AppTheme.colors.text2,
    )
    if (stale) {
        Text(
            text = stringResource(
                R.string.ratings_screen_refresh_hint_format,
                platformName ?: stringResource(R.string.ratings_screen_empty_fallback_platform),
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = AppTheme.colors.warn,
        )
    }
}

/**
 * The points-based rating facts (#962) as one plain line — "Overall rating: 74 ·
 * Silver". Deliberately just the two numbers the platform reported: no
 * thresholds, no progress-to-next-tier, no rewards board. The tier ladder is
 * DoorDash's own gamification; gig.log records it so a later "did my $/hr move
 * after the tier changed?" question has an anchor, and renders nothing that would
 * nudge the dasher toward playing it (dev ruling 2026-07-30).
 */
@Composable
private fun PointsRatingFacts(state: RatingsUiState) {
    if (!state.hasPointsRating) return
    val points = state.overallRatingPoints
    val tier = state.tierLabel
    val text = when {
        points != null && tier != null ->
            stringResource(R.string.ratings_screen_points_and_tier_format, Formats.commaInt(points), tier)
        points != null -> stringResource(R.string.ratings_screen_points_format, Formats.commaInt(points))
        else -> stringResource(R.string.ratings_screen_tier_format, tier.orEmpty())
    }
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = AppTheme.colors.text2,
    )
}

/** Customer rating (0–5), on-time and completion (0–100%) as gauge rings. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeadlineGauges(state: RatingsUiState) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        state.customerRating?.let {
            AppGaugeRing(
                progress = (it / 5.0).toFloat(),
                value = Formats.decimal(it, digits = 2),
                label = stringResource(R.string.ratings_screen_gauge_customer),
                color = AppTheme.colors.accent,
            )
        }
        state.onTimeRate?.let {
            AppGaugeRing(
                progress = (it / 100.0).toFloat(),
                value = percentText(it),
                label = stringResource(R.string.ratings_screen_gauge_on_time),
                color = AppTheme.colors.accent,
            )
        }
        state.completionRate?.let {
            AppGaugeRing(
                progress = (it / 100.0).toFloat(),
                value = percentText(it),
                label = stringResource(R.string.ratings_screen_gauge_completion),
                color = AppTheme.colors.accent,
            )
        }
    }
}

/** Acceptance + quality rate, then the 30-day / lifetime delivery counts. */
@Composable
private fun StandingTiles(state: RatingsUiState) {
    val tiles = buildList {
        state.acceptanceRate?.let { add(stringResource(R.string.ratings_screen_tile_acceptance) to percentText(it)) }
        state.qualityRate?.let { add(stringResource(R.string.ratings_screen_tile_quality) to percentText(it)) }
        state.deliveriesLast30Days?.let { add(stringResource(R.string.ratings_screen_tile_deliveries_30d) to Formats.commaInt(it)) }
        state.lifetimeDeliveries?.let { add(stringResource(R.string.ratings_screen_tile_lifetime_deliveries) to Formats.commaInt(it)) }
    }
    TileGrid(tiles)
}

/** Shopping-quality percentages + lifetime shop count (shop platforms only). */
@Composable
private fun ShoppingQualityTiles(state: RatingsUiState) {
    val tiles = buildList {
        state.originalItemsFoundRate?.let { add(stringResource(R.string.ratings_screen_tile_original_items_found) to percentText(it)) }
        state.totalItemsFoundRate?.let { add(stringResource(R.string.ratings_screen_tile_total_items_found) to percentText(it)) }
        state.substitutionIssuesRate?.let { add(stringResource(R.string.ratings_screen_tile_substitution_issues) to percentText(it)) }
        state.itemsWithQualityIssuesRate?.let { add(stringResource(R.string.ratings_screen_tile_quality_issues) to percentText(it)) }
        state.itemsWrongOrMissingRate?.let { add(stringResource(R.string.ratings_screen_tile_wrong_or_missing) to percentText(it)) }
        state.lifetimeShoppingOrders?.let { add(stringResource(R.string.ratings_screen_tile_lifetime_shops) to Formats.commaInt(it)) }
    }
    TileGrid(tiles)
}

/** Lays a list of (label, value) tiles two-per-row; the odd tile fills its row. */
@Composable
private fun TileGrid(tiles: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        tiles.chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                pair.forEach { (label, value) ->
                    AppStatTile(
                        label = label,
                        value = value,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun RatingsEmpty(platformName: String?, modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        AppCard {
            Text(
                text = stringResource(R.string.ratings_screen_empty_title),
                style = AppTheme.num.lgNum,
                color = AppTheme.colors.text,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(
                    R.string.ratings_screen_empty_desc_format,
                    platformName ?: stringResource(R.string.ratings_screen_empty_fallback_platform),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = AppTheme.colors.text2,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Renders a 0–100 rate as an integer percent, e.g. `95.0` → "95%". */
private fun percentText(rate: Double): String = "${Formats.decimal(rate, digits = 0)}%"
