package cloud.trotter.log.gig.feature.dashboard.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.core.designsystem.component.AppChip
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.core.designsystem.time.rememberNow
import cloud.trotter.log.gig.core.designsystem.time.rememberTimeFormatter
import cloud.trotter.log.gig.domain.format.formatLongWeekdayMonthDay
import cloud.trotter.log.gig.feature.dashboard.R
import java.time.LocalDate

/**
 * The Home header (#977 / brief §2): today's date, a **live** wall clock, and the app's own status
 * pill.
 *
 * Reactive UI rules 1–3: the clock is a real clock. It is driven by the shared [rememberNow] ticker
 * rather than by a state-machine emission, so it stays right while the driver looks at it — a frozen
 * clock on a screen that calls itself "Today" is exactly the stale value rule 5 warns about. The
 * per-second tick is funnelled through a [derivedStateOf] over the *formatted* string, so the
 * `Text` recomposes once a minute (when the rendered value actually changes) instead of 60×.
 *
 * [statusText] is resolved copy passed down by the host — the same `@StringRes` status vocabulary the
 * home screen has always shown (offline / looking for offers / heading to pickup / …), derived from
 * `AppState` in the ViewModel. This composable adds no status logic of its own.
 *
 * [onEndShift] (#1533), when non-null, shows "End shift…" under the status pill; the host decides when.
 */
@Composable
fun TodayHeader(
    today: LocalDate,
    statusText: String,
    dashing: Boolean,
    modifier: Modifier = Modifier,
    onEndShift: (() -> Unit)? = null,
) {
    val c = AppTheme.colors
    val formatter = rememberTimeFormatter()
    val now: State<Long> = rememberNow()
    // Reading `now.value` only inside the derivation keeps this composable off the 1-Hz invalidation
    // path: it recomposes when the rendered minute changes, not every tick.
    val clock by remember(formatter) { derivedStateOf { formatter(now.value) } }

    HeaderLayout(modifier = modifier.fillMaxWidth()) {
        Column {
            Text(
                text = formatLongWeekdayMonthDay(today),
                style = MaterialTheme.typography.titleMedium,
                color = c.text,
            )
            Text(text = clock, style = AppTheme.num.mdNum, color = c.text2)
        }
        AppChip(
            text = statusText,
            color = if (dashing) c.good else c.neutral,
            container = if (dashing) c.goodBg else c.neutralBg,
        )
        if (onEndShift != null) {
            TextButton(onClick = onEndShift) { Text(stringResource(R.string.dashboard_end_shift_action)) }
        }
    }
}

/**
 * The date block, then the status pill and the optional end-shift button (#1498).
 *
 * Beside: the date at the start, the pill and the button stacked at the end, centred against each
 * other, as long as the date and the pill each fit on one line with [HEADER_GAP] between them.
 * Otherwise (200 % text, a long status) the pill and the button drop under the date at the start
 * edge, so the pill never wraps inside itself while there is a full line it could use.
 */
@Composable
private fun HeaderLayout(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val date = measurables.first()
        val status = measurables.drop(1)
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val statusWidth = status.maxOfOrNull { it.maxIntrinsicWidth(Constraints.Infinity) } ?: 0
        val beside = !constraints.hasBoundedWidth ||
            date.maxIntrinsicWidth(Constraints.Infinity) + HEADER_GAP.roundToPx() + statusWidth <= width

        if (beside) {
            val statusPlaceables = status.map { it.measure(loose) }
            val statusColumn = statusPlaceables.maxOfOrNull { it.width } ?: 0
            val dateMax = if (loose.hasBoundedWidth) (loose.maxWidth - statusColumn).coerceAtLeast(0) else loose.maxWidth
            val datePlaceable = date.measure(loose.copy(maxWidth = dateMax))
            val statusHeight = statusPlaceables.sumOf { it.height }
            val height = constraints.constrainHeight(maxOf(datePlaceable.height, statusHeight))
            val layoutWidth = constraints.constrainWidth(if (constraints.hasBoundedWidth) width else datePlaceable.width + statusColumn)
            layout(layoutWidth, height) {
                datePlaceable.placeRelative(0, (height - datePlaceable.height) / 2)
                var y = (height - statusHeight) / 2
                statusPlaceables.forEach { it.placeRelative(layoutWidth - it.width, y); y += it.height }
            }
        } else {
            val datePlaceable = date.measure(loose)
            val statusPlaceables = status.map { it.measure(loose) }
            val gap = STACK_GAP.roundToPx()
            val height = constraints.constrainHeight(datePlaceable.height + gap + statusPlaceables.sumOf { it.height })
            layout(width, height) {
                datePlaceable.placeRelative(0, 0)
                var y = datePlaceable.height + gap
                statusPlaceables.forEach { it.placeRelative(0, y); y += it.height }
            }
        }
    }
}

private val HEADER_GAP = 12.dp
private val STACK_GAP = 8.dp
