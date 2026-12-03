package cloud.trotter.log.gig.ui.main.playbook

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.BestHours
import cloud.trotter.log.gig.domain.analytics.BestHoursList
import cloud.trotter.log.gig.domain.analytics.PlannedWindow
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanner
import cloud.trotter.log.gig.domain.analytics.WindowProgress
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatWeekdayShort
import cloud.trotter.log.gig.domain.format.hourRangeLabel
import cloud.trotter.log.gig.ui.components.HairlineDivider
import cloud.trotter.log.gig.ui.main.plan.weekdayPlural
import java.time.DayOfWeek

/**
 * **My best hours so far** (#1513): up to three windows of the last 12 weeks, best first, each as "Fri 5–8 PM",
 * "$24/hr" and its evidence, "6 Fridays". "So far" keeps the top row from reading as a promise. Then the By weekday
 * row, which opens each weekday's hours.
 *
 * While no window has enough days the list shows how close each candidate is ("2 of 3 Fridays") under the rule that
 * ranks them; before any shift in the 12 weeks, one line on when it fills in.
 */
@Composable
internal fun BestHoursSection(list: BestHoursList, onOpenWeekday: () -> Unit) {
    when (list) {
        BestHoursList.NoShifts -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.best_hours_none_title), style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.text)
            Text(
                stringResource(R.string.best_hours_none_body_format, WeeklyPlanner.MIN_SAMPLE_DAYS),
                style = MaterialTheme.typography.bodyMedium,
                color = AppTheme.colors.text2,
            )
        }
        is BestHoursList.NotEnoughYet -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BestHoursHeader(stringResource(R.string.best_hours_not_enough_subtitle_format, WeeklyPlanner.MIN_SAMPLE_DAYS))
            if (list.candidates.isNotEmpty()) {
                AppCard(Modifier.fillMaxWidth()) {
                    list.candidates.forEachIndexed { index, candidate ->
                        if (index > 0) HairlineDivider(gap = 0.dp)
                        ProgressRow(candidate)
                    }
                }
            }
            ByWeekdayRow(onOpenWeekday)
        }
        is BestHoursList.Ranked -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BestHoursHeader(stringResource(R.string.best_hours_subtitle_format, BestHours.WEEKS))
            AppCard(Modifier.fillMaxWidth()) {
                list.windows.forEachIndexed { index, window ->
                    if (index > 0) HairlineDivider(gap = 0.dp)
                    WindowRow(window)
                }
            }
            ByWeekdayRow(onOpenWeekday)
        }
    }
}

/** "My best hours so far" and the line that says what the rows are. */
@Composable
internal fun BestHoursHeader(subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.best_hours_title), style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.text)
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.text2)
    }
}

/** "Fri 5–8 PM" over "6 Fridays", the rate on the right. */
@Composable
private fun WindowRow(window: PlannedWindow) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(windowLabel(window.dayIndex, window.startHour, window.endHourExclusive), style = MaterialTheme.typography.bodyLarge, color = AppTheme.colors.text)
            Text(
                stringResource(R.string.best_hours_days_format, window.sampleCount, weekdayPlural(window.dayIndex)),
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.text2,
            )
        }
        // A ranked window always has a rate: the planner never ranks one without a median.
        window.dollarsPerHour?.let { rate ->
            Text(
                stringResource(R.string.best_hours_rate_format, Formats.money0(rate)),
                Modifier.padding(start = 12.dp),
                style = AppTheme.num.smNum,
                color = AppTheme.colors.text,
            )
        }
    }
}

/** "Fri 5–8 PM" with "2 of 3 Fridays" on the right. */
@Composable
private fun ProgressRow(candidate: WindowProgress) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            windowLabel(candidate.dayIndex, candidate.startHour, candidate.endHourExclusive),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = AppTheme.colors.text,
        )
        Text(
            stringResource(R.string.best_hours_progress_format, candidate.days, candidate.daysNeeded, weekdayPlural(candidate.dayIndex)),
            Modifier.padding(start = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = AppTheme.colors.text2,
        )
    }
}

/** The By weekday row: one tap to each weekday's hours. */
@Composable
internal fun ByWeekdayRow(onOpenWeekday: () -> Unit) {
    PlanLinkRow(
        label = stringResource(R.string.best_hours_by_weekday),
        clickLabel = stringResource(R.string.best_hours_by_weekday_open),
        onClick = onOpenWeekday,
        modifier = Modifier.testTag(BY_WEEKDAY_TAG),
    )
}

/** A card holding one row that opens a screen: its label and a chevron. [modifier] goes on the clickable row. */
@Composable
internal fun PlanLinkRow(label: String, clickLabel: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(Modifier.fillMaxWidth(), contentPadding = false) {
        PlanLinkLine(
            label,
            modifier
                .clickable(onClickLabel = clickLabel, role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 14.dp),
        )
    }
}

/** A label and a chevron; the caller makes the line clickable and pads it. */
@Composable
internal fun PlanLinkLine(label: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = AppTheme.colors.text)
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = AppTheme.colors.text2,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** "Fri 5–8 PM": the weekday's short name and the hour range, through the one range label. */
@Composable
internal fun windowLabel(dayIndex: Int, startHour: Int, endHourExclusive: Int): String = stringResource(
    R.string.best_hours_window_format,
    formatWeekdayShort(DayOfWeek.of(dayIndex.coerceIn(0, 6) + 1)),
    hourRangeLabel(startHour, endHourExclusive),
)

/** The By weekday row's test tag. */
internal const val BY_WEEKDAY_TAG = "plan-by-weekday"
