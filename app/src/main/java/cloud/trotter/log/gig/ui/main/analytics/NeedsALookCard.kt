package cloud.trotter.log.gig.ui.main.analytics

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.ui.components.HairlineDivider
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.PeriodEconomics
import cloud.trotter.log.gig.domain.format.Formats

/**
 * One review item on the "Needs a look" card (#973 / brief §4.2) — the same underlying flags the
 * Money tab used to render as a stack of separate amber callouts, now rows of one card.
 *
 * [action] is the row's own affordance (the label the row shows and the lambda it fires) or null for
 * an item that is purely informational today. Consolidation is a *layout* change only: no flag was
 * added, dropped, or re-thresholded, and each actionable row keeps exactly the action it had.
 */
internal data class ReviewItem(
    val text: String,
    val action: ReviewAction? = null,
    /** True for the stronger signal (an over-count) — rendered in the bad tone rather than warn. */
    val severe: Boolean = false,
)

internal data class ReviewAction(val label: String, val onClick: () -> Unit)

/**
 * Which review flags a window raises, and in what order (#973) — pure, Compose-free, so the *gating*
 * can be proved without rendering. The copy that describes each flag is a separate concern and lives
 * in [reviewItems].
 *
 * Every threshold here is carried over unchanged from the standalone callouts this card consolidated:
 * the same money epsilon and the same COUNT gate on the "(No session)" bucket (a pay-less orphan is
 * still a categorizable item). Accepted offers with no delivery are a shift check (#1517), judged by
 * `ShiftChecks` alone, so no flag here counts them.
 */
internal object ReviewFlags {

    /** The review signals, in the order the card lists them. */
    enum class Flag {
        /** Reported pay not matched to a recorded delivery. */
        UNATTRIBUTED,

        /** The #701 mirror: captured pay exceeding what the platform reported. Display-only. */
        OVER_ATTRIBUTED,

        /** The "(No session)" bucket (#660) — deliveries not tied to any dash. Actionable. */
        NO_SESSION,
    }

    fun of(economics: PeriodEconomics): List<Flag> = buildList {
        if (economics.unattributedPay > UNATTRIBUTED_EPSILON) add(Flag.UNATTRIBUTED)
        if (economics.overAttributedPay > UNATTRIBUTED_EPSILON) add(Flag.OVER_ATTRIBUTED)
        if (economics.noSessionDeliveries > 0) add(Flag.NO_SESSION)
    }
}

/**
 * The window's review rows: [ReviewFlags.of] decides WHICH, [reviewRows] resolves each one's copy,
 * and this attaches the hub's own in-place actions.
 */
@Composable
internal fun reviewItems(
    economics: PeriodEconomics,
    onOpenNoSession: () -> Unit,
): List<ReviewItem> = reviewRows(economics).map { (flag, item) ->
    when (flag) {
        ReviewFlags.Flag.UNATTRIBUTED, ReviewFlags.Flag.OVER_ATTRIBUTED -> item
        ReviewFlags.Flag.NO_SESSION -> item.copy(
            action = ReviewAction(
                label = stringResource(R.string.money_tab_no_session_callout_click_label),
                onClick = onOpenNoSession,
            ),
        )
    }
}

/** Each raised flag paired with its copy — the one place a flag's wording is resolved. */
@Composable
private fun reviewRows(economics: PeriodEconomics): List<Pair<ReviewFlags.Flag, ReviewItem>> =
    ReviewFlags.of(economics).map { flag ->
        flag to when (flag) {
            ReviewFlags.Flag.UNATTRIBUTED -> ReviewItem(
                text = stringResource(
                    R.string.money_tab_unattributed_callout_format,
                    Formats.money(economics.unattributedPay),
                ),
            )
            // An over-count is a stronger signal than an unattributed bonus/adjustment — the tone the
            // standalone callout carried via badBg.
            ReviewFlags.Flag.OVER_ATTRIBUTED -> ReviewItem(
                text = stringResource(
                    R.string.money_tab_over_attributed_callout_format,
                    Formats.money(economics.overAttributedPay),
                ),
                severe = true,
            )
            // Already inside BOTH gross and net (#660 piece 1), so this row is the visible data-quality
            // signal, not a missing figure. Tapping opens the categorize flow, which heals the overlap.
            ReviewFlags.Flag.NO_SESSION -> ReviewItem(
                text = stringResource(
                    R.string.money_tab_no_session_callout_format,
                    Formats.money(economics.noSessionPay),
                    Formats.commaInt(economics.noSessionDeliveries),
                    if (economics.noSessionDeliveries == 1) {
                        stringResource(R.string.time_tab_delivery_singular)
                    } else {
                        stringResource(R.string.time_tab_delivery_plural)
                    },
                ),
            )
        }
    }

/**
 * "Needs a look (2)" (#973 / brief §4.2) — the consolidated review card, a **hairline row list** since
 * #1024 B6. Four stacked amber strips read as four alarms; one card with a count in its header reads
 * as one list of chores, which is what they are, and dividers are what make a list look like one.
 * Renders nothing at all when the window is clean.
 *
 * Presentation only: this file is the one owner of the flags, their thresholds, their copy and
 * their actions.
 */
@Composable
internal fun NeedsALookCard(items: List<ReviewItem>, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    AppCard(modifier = modifier.fillMaxWidth()) {
        ReviewList(items = items)
    }
}

/** The card's contents without its container: the count title over the flag rows. */
@Composable
internal fun ReviewList(items: List<ReviewItem>, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.money_tab_needs_a_look_title_format, Formats.commaInt(items.size)),
            style = MaterialTheme.typography.labelMedium,
            color = c.warn,
        )
        Spacer(Modifier.height(10.dp))
        items.forEachIndexed { index, item ->
            if (index > 0) HairlineDivider()
            val action = item.action
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .let { base ->
                        if (action == null) {
                            base
                        } else {
                            base.heightIn(min = 48.dp)
                                .clickable(onClickLabel = action.label, role = Role.Button) { action.onClick() }
                        }
                    },
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.severe) c.bad else c.text2,
                    )
                }
                if (action != null) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = action.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = c.accent,
                    )
                }
            }
        }
    }
}
