package cloud.trotter.log.gig.ui.main.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholder
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholderLine
import cloud.trotter.log.gig.core.designsystem.component.CouldNotLoad
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatMonthDay
import cloud.trotter.log.gig.domain.format.formatWeekdayShort
import cloud.trotter.log.gig.domain.analytics.SavedWeeklyPlan
import cloud.trotter.log.gig.feature.dashboard.components.DashboardRow
import cloud.trotter.log.gig.feature.dashboard.components.DashboardRowLine
import cloud.trotter.log.gig.feature.dashboard.components.DashboardRowTitle
import cloud.trotter.log.gig.feature.dashboard.components.TITLE_GAP
import cloud.trotter.log.gig.feature.dashboard.components.WeekCard
import cloud.trotter.log.gig.ui.components.RebuildingRecords
import cloud.trotter.log.gig.ui.main.analytics.ShiftToCheck
import cloud.trotter.log.gig.ui.main.analytics.landingRowOf
import cloud.trotter.log.gig.ui.main.analytics.recap.RecapComparisonLines

/**
 * Home's "This week" card (#1521): the week's Earned and Recap's comparison under it, the plan row, and a shift to
 * check when there is one. The figures and the check row are `:app` copy (Recap's), handed to the feature module's
 * [WeekCard] as slots.
 *
 * The figures row opens Recap on this week, except while the card shows Retry. While the records rebuild, the figures
 * and the check row are held back. One shift to check opens that shift's page at the row concerned; more open Recap,
 * which lists them.
 */
@Composable
internal fun HomeWeekCard(
    week: HomeWeek,
    plan: SavedWeeklyPlan?,
    onOpenRecap: () -> Unit,
    onOpenPlan: () -> Unit,
    onOpenShift: (sessionId: String, row: String?) -> Unit,
    onRetry: () -> Unit,
) {
    val figuresShown = week.loaded && !week.failed && week.records != RecordsStatus.REBUILDING
    val shifts = week.shiftsToCheck.takeIf { figuresShown }.orEmpty()
    val checkContent: (@Composable () -> Unit)? = remember(shifts, onOpenShift, onOpenRecap) {
        if (shifts.isEmpty()) null else ({ ShiftCheckRow(shifts, onOpenShift, onOpenRecap) })
    }
    WeekCard(
        plan = plan,
        onOpenRecap = onOpenRecap.takeUnless { week.failed },
        onOpenPlan = onOpenPlan,
        checkContent = checkContent,
    ) {
        when {
            week.failed -> CouldNotLoad(stringResource(R.string.home_week_could_not_load_what), onRetry)
            !week.loaded -> WeekPlaceholder()
            week.records == RecordsStatus.REBUILDING -> RebuildingRecords()
            week.noShift -> Text(
                stringResource(R.string.home_week_no_shifts),
                style = MaterialTheme.typography.bodyLarge,
                color = AppTheme.colors.text,
            )
            else -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.recap_measure_earned),
                    style = MaterialTheme.typography.labelMedium,
                    color = AppTheme.colors.text2,
                )
                Text(Formats.money(week.earned), style = AppTheme.num.xlNum, color = AppTheme.colors.text)
                week.comparison?.let { RecapComparisonLines(it) }
            }
        }
    }
}

/** Grey blocks shaped like the label, the figure and the comparison; read once as "Loading". */
@Composable
private fun WeekPlaceholder() {
    val loading = stringResource(R.string.common_loading)
    Column(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppPlaceholderLine(0.25f, contentDescription = null)
        AppPlaceholder(Modifier.fillMaxWidth(0.5f).height(36.dp), contentDescription = null)
        AppPlaceholderLine(0.6f, contentDescription = null)
    }
}

/** "1 shift to check" in the review tone, then that shift's day and app. */
@Composable
private fun ShiftCheckRow(
    shifts: List<ShiftToCheck>,
    onOpenShift: (sessionId: String, row: String?) -> Unit,
    onOpenRecap: () -> Unit,
) {
    val single = shifts.singleOrNull()
    DashboardRow(
        actionLabel = stringResource(R.string.dashboard_review_action),
        onClick = {
            if (single != null) onOpenShift(single.shift.sessionId, landingRowOf(single.checks)) else onOpenRecap()
        },
    ) {
        DashboardRowTitle(pluralStringResource(R.plurals.recap_checks_title, shifts.size, shifts.size), warn = true)
        if (single != null) {
            Spacer(Modifier.height(TITLE_GAP))
            DashboardRowLine(
                stringResource(
                    R.string.recap_check_shift_format,
                    formatWeekdayShort(single.date.dayOfWeek),
                    formatMonthDay(single.date),
                    single.shift.platform.displayName,
                ),
            )
        }
    }
}
