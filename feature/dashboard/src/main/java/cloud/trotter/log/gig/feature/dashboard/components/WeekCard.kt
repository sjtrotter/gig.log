package cloud.trotter.log.gig.feature.dashboard.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.SavedWeeklyPlan
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.feature.dashboard.R

/**
 * **This week** (#1024 section D4, reshaped by #1521): one card, up to three hairline-separated rows:
 *  1. the week's figures under the "This week" title, opening Recap on this week;
 *  2. the driver's saved **weekly plan** pointer, rendered only when a plan with real windows exists;
 *  3. a shift to check, supplied by the host as [checkContent] and rendered only when there is one.
 *
 * **Why the figures and the check are slots.** Recap owns the week's comparison, its copy and the shifts to check
 * (`ShiftChecks` judges them) in `:app`; a feature module cannot reach an `:app` owner and must never grow a second
 * copy of that copy, so the host composes [figures] and [checkContent] and this module owns only where they sit.
 * Null [checkContent] means every shift adds up, and the hairline above the row goes with it.
 *
 * Stateless, data-in / lambdas-out. Only the rows are clickable, never the card, so a tap always lands on the thing
 * the driver aimed at. A null [onOpenRecap] leaves the first row unclickable, for figures that hold a control of
 * their own (Retry).
 */
@Composable
fun WeekCard(
    plan: SavedWeeklyPlan?,
    onOpenRecap: (() -> Unit)?,
    onOpenPlan: () -> Unit,
    modifier: Modifier = Modifier,
    checkContent: (@Composable () -> Unit)? = null,
    figures: @Composable ColumnScope.() -> Unit,
) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        WeekRow(onOpenRecap = onOpenRecap, figures = figures)

        // A decoded plan can legally carry zero windows — the codec keeps the row when every window
        // fails validation — and "0 target hours across 0 windows" is not a plan. Treated as no plan
        // at the first consumer, the same convention the Playbook applies (#1024 part 1).
        if (plan != null && plan.windows.isNotEmpty()) {
            Hairline()
            PlanRow(plan = plan, onOpenPlan = onOpenPlan)
        }

        if (checkContent != null) {
            Hairline()
            checkContent()
        }
    }
}

/** Row 1: the title over the host's figures, and the way into Recap. */
@Composable
private fun WeekRow(onOpenRecap: (() -> Unit)?, figures: @Composable ColumnScope.() -> Unit) {
    val content: @Composable ColumnScope.() -> Unit = {
        DashboardRowTitle(stringResource(R.string.dashboard_week_title))
        Spacer(Modifier.height(TITLE_GAP))
        figures()
    }
    if (onOpenRecap == null) {
        Column(Modifier.fillMaxWidth(), content = content)
    } else {
        DashboardRow(
            actionLabel = stringResource(R.string.dashboard_week_recap_action),
            onClick = onOpenRecap,
            // Top, not centre: this row is tall (a title, a hero figure and its comparison), and an action label
            // floating at its vertical middle reads as belonging to the comparison.
            actionAlignment = Alignment.Top,
            content = content,
        )
    }
}

/**
 * Row 2 — `Your week is planned · 12 target hours across 4 windows · $280 projected`.
 *
 * The figures are the frozen [SavedWeeklyPlan]'s own — the numbers the driver committed to, not a
 * re-derivation that might have moved under them since — and "projected" is the word the row uses,
 * never "you'll earn" (§9).
 */
@Composable
private fun PlanRow(plan: SavedWeeklyPlan, onOpenPlan: () -> Unit) {
    DashboardRow(
        actionLabel = stringResource(R.string.dashboard_weekly_plan_pointer_action),
        onClick = onOpenPlan,
    ) {
        Text(
            text = stringResource(R.string.dashboard_weekly_plan_pointer_title),
            style = MaterialTheme.typography.bodyMedium,
            color = AppTheme.colors.text,
        )
        Spacer(Modifier.height(TITLE_GAP))
        DashboardRowLine(
            stringResource(
                R.string.dashboard_weekly_plan_pointer_detail_format,
                plan.totalHours,
                Formats.money0(plan.projectedKept),
            ),
        )
    }
}
