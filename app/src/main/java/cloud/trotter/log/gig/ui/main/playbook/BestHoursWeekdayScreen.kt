package cloud.trotter.log.gig.ui.main.playbook

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholderLine
import cloud.trotter.log.gig.core.designsystem.component.CouldNotLoad
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.BestHours
import cloud.trotter.log.gig.domain.analytics.HourReading
import cloud.trotter.log.gig.domain.analytics.HourRow
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.WeekdayHours
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatWeekdayFull
import cloud.trotter.log.gig.domain.format.hourLabel
import cloud.trotter.log.gig.domain.format.hourRangeLabel
import cloud.trotter.log.gig.ui.components.NetBar
import cloud.trotter.log.gig.ui.components.RebuildingRecords
import cloud.trotter.log.gig.ui.components.UpdatingRecordsLine
import cloud.trotter.log.gig.ui.main.plan.weekdayPlural
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

/**
 * By weekday (#1513), one tap below the Plan tab's best hours: weekday chips M to S, one weekday at a time, one row per
 * hour from the first hour worked to the last. Each row is a bar from $0 (the weekday's best window in the accent
 * colour, the other hours grey) with its rate and day count. An hour on fewer than 3 days says "More days needed"; an
 * hour never worked says "Not recorded", so it never reads as a bad hour; a weekday with no shift in the 12 weeks says
 * so in words. The key names the best window and its rate, the same window and rate the tab lists.
 *
 * No ticker: the figures move only when the record or the date does, and both arrive as state.
 */
@Composable
fun BestHoursWeekdayScreen(onBack: () -> Unit, viewModel: BestHoursWeekdayViewModel = hiltViewModel()) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    BestHoursWeekdayContent(uiState, onBack = onBack, onSelectDay = viewModel::selectDay, onRetry = viewModel::retry)
}

/** The By weekday Scaffold, stateless: tests and screenshots compose this. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BestHoursWeekdayContent(
    uiState: BestHoursWeekdayUiState,
    onBack: () -> Unit,
    onSelectDay: (Int) -> Unit,
    onRetry: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.best_hours_by_weekday)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_content_desc_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            UpdatingRecordsLine(updating = uiState.records == RecordsStatus.UPDATING && !uiState.failed)
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // The chips need no record: they show in every state.
                WeekdayChips(selected = uiState.dayIndex, onSelect = onSelectDay)
                val day = uiState.day
                when {
                    uiState.failed -> CouldNotLoad(what = stringResource(R.string.best_hours_could_not_load_what), onRetry = onRetry)
                    uiState.loading -> HoursPlaceholder(uiState.dayIndex)
                    uiState.records == RecordsStatus.REBUILDING -> RebuildingRecords()
                    day == null -> HoursPlaceholder(uiState.dayIndex)
                    day.daysWorked == 0 -> DayNotWorked(day.dayIndex)
                    else -> {
                        WeekdayLabel(day.dayIndex)
                        HoursCard(day, barMax = uiState.week?.barMax ?: 0.0)
                    }
                }
            }
        }
    }
}

/** M T W T F S S, one picked. Each chip reads its weekday's full name. */
@Composable
private fun WeekdayChips(selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (index in 0 until DAYS) {
            val day = DayOfWeek.of(index + 1)
            val name = formatWeekdayFull(day)
            FilterChip(
                selected = index == selected,
                onClick = { onSelect(index) },
                label = {
                    Text(
                        day.getDisplayName(TextStyle.NARROW, Locale.getDefault()),
                        Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = name },
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                },
                modifier = Modifier.weight(1f).testTag(weekdayChipTag(index)),
            )
        }
    }
}

/** "Fridays, last 12 weeks, Est. Profit per hour". */
@Composable
private fun WeekdayLabel(dayIndex: Int) {
    Text(
        stringResource(R.string.best_hours_weekday_label_format, weekdayPlural(dayIndex), BestHours.WEEKS),
        style = MaterialTheme.typography.bodyMedium,
        color = AppTheme.colors.text2,
    )
}

/** "No Mondays worked", "In the last 12 weeks.": words, no empty chart. */
@Composable
private fun DayNotWorked(dayIndex: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.best_hours_day_off_title_format, weekdayPlural(dayIndex)),
            style = MaterialTheme.typography.titleMedium,
            color = AppTheme.colors.text,
        )
        Text(
            stringResource(R.string.best_hours_day_off_body_format, BestHours.WEEKS),
            style = MaterialTheme.typography.bodyMedium,
            color = AppTheme.colors.text2,
        )
    }
}

/** One row per hour, then the key. */
@Composable
private fun HoursCard(day: WeekdayHours, barMax: Double) {
    AppCard(Modifier.fillMaxWidth()) {
        day.rows.forEach { row -> HourLine(row, barMax) }
        HoursKey(day)
    }
}

/**
 * "5 PM  $23" over the bar and "6 days"; "More days needed" and its day count; or "Not recorded". The bar runs from
 * $0 on the week's shared scale, so switching weekdays never rescales it.
 */
@Composable
private fun HourLine(row: HourRow, barMax: Double) {
    val c = AppTheme.colors
    val hour = hourLabel(row.hour)
    val reading = row.reading
    val rate = (reading as? HourReading.Ranked)?.let { Formats.money0(it.dollarsPerHour) }
    val days = when (reading) {
        is HourReading.Ranked -> reading.days
        is HourReading.MoreDaysNeeded -> reading.days
        HourReading.NotRecorded -> 0
    }
    val dayCount = if (days > 0) pluralStringResource(R.plurals.best_hours_hour_days, days, days) else null
    val message = when (reading) {
        is HourReading.Ranked -> null
        is HourReading.MoreDaysNeeded -> stringResource(R.string.best_hours_more_days)
        HourReading.NotRecorded -> stringResource(R.string.best_hours_not_recorded)
    }
    val description = listOfNotNull(hour, rate, message, dayCount).joinToString(", ")
    Column(
        Modifier
            .fillMaxWidth()
            .testTag(hourRowTag(row.hour))
            .clearAndSetSemantics { contentDescription = description }
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth()) {
            Text(hour, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = c.text)
            if (rate != null) Text(rate, style = AppTheme.num.smNum, color = c.text)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (reading is HourReading.Ranked) {
                    val fraction = if (barMax > 0.0) (reading.dollarsPerHour / barMax).toFloat() else 0f
                    NetBar(fraction = fraction, color = if (row.inBestWindow) c.accent else c.neutral, height = BAR_HEIGHT)
                } else {
                    Text(message.orEmpty(), style = MaterialTheme.typography.bodySmall, color = c.text2)
                }
            }
            if (dayCount != null) {
                Text(
                    dayCount,
                    Modifier.padding(start = 12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.text2,
                )
            }
        }
    }
}

/** "Best window, 5–8 PM, $24/hr" in the accent; "Other hours" in grey. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HoursKey(day: WeekdayHours) {
    val c = AppTheme.colors
    val best = day.bestWindow
    val bestRate = best?.dollarsPerHour
    val others = day.rows.any { it.reading is HourReading.Ranked && !it.inBestWindow }
    if (bestRate == null && !others) return
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (best != null && bestRate != null) {
            KeyItem(
                stringResource(
                    R.string.best_hours_legend_best_format,
                    hourRangeLabel(best.startHour, best.endHourExclusive),
                    stringResource(R.string.best_hours_rate_format, Formats.money0(bestRate)),
                ),
                c.accent,
            )
        }
        if (others) KeyItem(stringResource(R.string.best_hours_legend_other), c.neutral)
    }
}

@Composable
private fun KeyItem(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.width(16.dp).height(BAR_HEIGHT).clip(MaterialTheme.shapes.extraSmall).background(color))
        Text(label, style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.text2)
    }
}

/** The weekday's label, then grey blocks shaped like the hour rows. TalkBack reads the blocks once as "Loading". */
@Composable
private fun HoursPlaceholder(dayIndex: Int) {
    val loading = stringResource(R.string.common_loading)
    WeekdayLabel(dayIndex)
    AppCard(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = loading }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PLACEHOLDER_WIDTHS.forEach { AppPlaceholderLine(it, height = 18.dp, contentDescription = null) }
        }
    }
}

private const val DAYS = 7
private val BAR_HEIGHT = 12.dp
private val PLACEHOLDER_WIDTHS = listOf(0.40f, 0.62f, 0.88f, 0.94f, 0.80f, 0.52f, 0.36f, 0.24f)

/** A weekday chip's test tag, 0=Monday. */
internal fun weekdayChipTag(dayIndex: Int): String = "best-hours-day-$dayIndex"

/** An hour row's test tag. */
internal fun hourRowTag(hour: Int): String = "best-hours-hour-$hour"
