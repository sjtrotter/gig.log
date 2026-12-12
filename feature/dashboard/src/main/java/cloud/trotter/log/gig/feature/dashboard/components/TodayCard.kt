package cloud.trotter.log.gig.feature.dashboard.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.text.EMPTY_VALUE
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.core.designsystem.time.rememberNow
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmap
import cloud.trotter.log.gig.domain.analytics.PeriodEconomics
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatDuration
import cloud.trotter.log.gig.feature.dashboard.R
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * **Today** (#1024 section D1) — ONE card for the whole day: what the day has kept so far, the four
 * figures behind it, then a hairline and the plan for the hours still ahead.
 *
 * It is the merge of #977's two separate cards (`SoFarToday` + `TodayPlanCard`). Both were about
 * today, so two cards said so twice, and the repetition was the point of #1024: *one number, one
 * place*. Nothing was re-derived in the merge — the record half reads the same rolling `TODAY`
 * [PeriodEconomics] and the plan half runs the same `DayPlanner` over the same lifetime heatmap
 * ([TodayPlanSection]); only the containers changed.
 *
 * **Hierarchy, not equality.** Kept money is the card's one large figure; net/hr · drops · miles ·
 * online sit under it as inline label/value pairs rather than four boxed `AppStatTile`s of equal
 * weight, so the card has a point instead of a grid. Their `sub` captions ("after real costs",
 * "while online") are gone with them (#1024 D3) — that vocabulary belongs to the screen's single
 * `How these numbers work` footer now. The "while online" denominator did NOT go with the caption:
 * it moved into the figure's own label, because a rate whose denominator is only findable inside a
 * collapsed footer reads as an all-day rate, which it is not.
 *
 * §9 honesty is unchanged: a null `netPerHour` renders [EMPTY_VALUE], never `$0.00/hr` (#936's
 * discipline applied to a read surface), an un-dashed day shows the same em dash for online rather
 * than a fabricated `0s`, and every state of the plan half still states its own reason. A day with nothing
 * recorded and no shift running ([nothingRecorded]) says so in one line in place of the figures (#1448).
 */
@Composable
fun TodayCard(
    economics: PeriodEconomics,
    today: LocalDate,
    heatmap: EarningsHeatmap,
    sessionStartedAt: Long?,
    modifier: Modifier = Modifier,
) {
    val c = AppTheme.colors
    AppCard(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.dashboard_today_title),
            style = MaterialTheme.typography.labelMedium,
            // text2, the pair of "THIS WEEK" (#1447 N4): a label is information, never the faintest grey.
            color = c.text2,
        )
        Spacer(Modifier.height(6.dp))
        if (sessionStartedAt == null && economics.nothingRecorded()) {
            Text(
                text = stringResource(R.string.dashboard_today_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = c.text2,
            )
        } else {
            Text(
                text = Formats.money(economics.netProfit),
                style = AppTheme.num.xlNum,
                color = if (economics.netProfit >= 0.0) c.good else c.bad,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.dashboard_today_stat_kept),
                style = MaterialTheme.typography.labelMedium,
                color = c.neutral,
            )

            Spacer(Modifier.height(ROW_GAP))
            InlineFigures(economics = economics, sessionStartedAt = sessionStartedAt)
        }

        Hairline()

        TodayPlanSection(today = today, heatmap = heatmap)
    }
}

/** No delivery, no online time and no pay in the period: the card says so instead of printing zeros. */
private fun PeriodEconomics.nothingRecorded(): Boolean =
    totals.deliveries == 0 && totals.onlineDuration == 0L && grossEarnings == 0.0

/**
 * `Profit/hr online · Deliveries · Miles · Online` — the day's supporting figures, evenly weighted
 * against each other and all of them subordinate to the kept headline above.
 *
 * Four across when every figure fits its quarter, else two by two, else one column ([FigureGrid],
 * #1498): at 200 % text a quarter of a phone is too narrow, and a squeezed figure broke "$16.57"
 * into "$16.5" / "7", which reads as a different number.
 */
@Composable
private fun InlineFigures(economics: PeriodEconomics, sessionStartedAt: Long?) {
    FigureGrid(modifier = Modifier.fillMaxWidth()) {
        InlineFigure(
            label = stringResource(R.string.dashboard_today_stat_net_per_hour),
            // Null is "not measurable yet", which an em dash says and `$0.00` lies about.
            value = economics.netPerHour?.let { Formats.money(it) } ?: EMPTY_VALUE,
        )
        InlineFigure(
            label = stringResource(R.string.dashboard_today_stat_drops),
            value = Formats.commaInt(economics.totals.deliveries),
        )
        InlineFigure(
            label = stringResource(R.string.dashboard_today_stat_miles),
            value = Formats.decimal(economics.totals.miles),
        )
        OnlineFigure(
            onlineMillis = economics.totals.onlineDuration,
            sessionStartedAt = sessionStartedAt,
        )
    }
}

/**
 * Online time, in the only two shapes that are true (#1024 review item 12 — Reactive UI rule 1).
 *
 * The read-model's `onlineDuration` is a **settled sum** over the day's sessions, recomputed when the
 * projector folds an event. While a dash is running that makes it a live value that does not tick:
 * a driver idling between offers watches it sit still for as long as nothing folds, which is exactly
 * the "frozen-looking value" rule 5 calls a defect. There is no live-total anchor to derive from
 * either — adding the elapsed tail to the settled sum would double-count the part already folded.
 *
 * So the figure changes what it *is* rather than pretending: with a dash active it reports the
 * current dash's elapsed time from the session's own `startedAt` anchor, ticking through
 * [rememberNow] (rule 2 — the state holds the anchor, the composable derives the value), under a
 * label that says so. With no dash running there is nothing live to be stale about, so it reports
 * the day's settled total. A dash that has just started reads `0s` and immediately counts, instead
 * of the em dash a zero-duration settled read would have shown for its first minutes.
 *
 * The ticker read is deliberately inside this leaf composable: Compose invalidates the scope that
 * read the state, so the per-second tick recomposes one `Text`, not the card.
 */
@Composable
private fun OnlineFigure(onlineMillis: Long, sessionStartedAt: Long?, modifier: Modifier = Modifier) {
    if (sessionStartedAt != null) {
        val now by rememberNow()
        InlineFigure(
            label = stringResource(R.string.dashboard_today_stat_on_dash),
            value = formatDuration(now - sessionStartedAt),
            modifier = modifier,
        )
        return
    }
    InlineFigure(
        label = stringResource(R.string.dashboard_today_stat_online),
        // A day with no dash has no online span; "0s" would read as a measurement of nothing.
        value = onlineMillis.takeIf { it > 0L }?.let { formatDuration(it) } ?: EMPTY_VALUE,
        modifier = modifier,
    )
}

/**
 * A value over its label. Measured by [FigureMeasurePolicy], so its min intrinsic width is the
 * narrowest width that keeps the value on one line and breaks the label only between words.
 */
@Composable
private fun InlineFigure(label: String, value: String, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Layout(
        content = {
            Text(text = value, style = AppTheme.num.mdNum, color = c.text)
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = c.neutral)
        },
        modifier = modifier,
        measurePolicy = FigureMeasurePolicy,
    )
}

/** Value then label, stacked at the start edge like a `Column`; see [InlineFigure] for the intrinsics. */
private object FigureMeasurePolicy : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = measurables.map { it.measure(loose) }
        val width = constraints.constrainWidth(placeables.maxOf { it.width })
        val height = constraints.constrainHeight(placeables.sumOf { it.height })
        return layout(width, height) {
            var y = 0
            placeables.forEach { it.placeRelative(0, y); y += it.height }
        }
    }

    // The value never wraps (its whole width); the label may wrap, but only where its line breaker allows.
    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        maxOf(measurables[0].maxIntrinsicWidth(height), measurables[1].minIntrinsicWidth(height))

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        measurables.maxOf { it.maxIntrinsicWidth(height) }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        measurables.sumOf { it.minIntrinsicHeight(width) }

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        measurables.sumOf { it.maxIntrinsicHeight(width) }
}

/**
 * Equal columns, [FIGURE_GAP] apart: all children across when each one's min intrinsic width fits its
 * column, else two across, else one. Measured, not keyed to the font scale, so a narrow screen at
 * 100 % reflows too and a wide one at 200 % keeps its row. Rows are top-aligned, [ROW_GAP] apart.
 */
@Composable
private fun FigureGrid(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val gap = FIGURE_GAP.roundToPx()
        val count = measurables.size
        val need = measurables.maxOfOrNull { it.minIntrinsicWidth(Constraints.Infinity) } ?: 0
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else count * need + (count - 1).coerceAtLeast(0) * gap
        val columns = listOf(count, 2, 1).filter { it in 1..count }
            .firstOrNull { (width - gap * (it - 1)) / it >= need } ?: 1
        val cells = columnWidths(width - gap * (columns - 1), columns)
        val placeables = measurables.mapIndexed { i, m ->
            val cell = cells[i % columns]
            m.measure(Constraints(minWidth = cell, maxWidth = cell, maxHeight = constraints.maxHeight))
        }
        val rows = placeables.chunked(columns)
        val rowGap = ROW_GAP.roundToPx()
        val height = rows.sumOf { row -> row.maxOf { it.height } } + rowGap * (rows.size - 1).coerceAtLeast(0)
        layout(constraints.constrainWidth(width), constraints.constrainHeight(height)) {
            var y = 0
            rows.forEach { row ->
                var x = 0
                row.forEachIndexed { i, p -> p.placeRelative(x, y); x += cells[i] + gap }
                y += row.maxOf { it.height } + rowGap
            }
        }
    }
}

/**
 * Splits [space] into [columns] widths the way a `Row` of equal weights does: each column the rounded
 * share, and the rounding remainder spread one pixel at a time from the first column, so four across
 * places exactly where the weighted `Row` it replaced did.
 */
private fun columnWidths(space: Int, columns: Int): IntArray {
    val share = space.toFloat() / columns
    val rounded = share.roundToInt()
    var remainder = space - rounded * columns
    return IntArray(columns) {
        val unit = remainder.sign
        remainder -= unit
        (rounded + unit).coerceAtLeast(0)
    }
}

private val FIGURE_GAP = 12.dp
