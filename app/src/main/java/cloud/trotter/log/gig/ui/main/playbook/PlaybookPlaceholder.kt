package cloud.trotter.log.gig.ui.main.playbook

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholder
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholderLine
import cloud.trotter.log.gig.domain.analytics.BestHours

/**
 * The Plan tab before its first read. Words and controls that need no record show at once (the best hours' title and
 * line, the By weekday row); every figure is a grey block in the shape it will take: three best-hour rows, the plan
 * card's lines and the top three store rows. Never an empty list or $0.00. TalkBack reads the blocks once as "Loading".
 */
@Composable
internal fun PlaybookPlaceholder(onOpenWeekday: () -> Unit, modifier: Modifier = Modifier) {
    val loading = stringResource(R.string.common_loading)
    Column(
        modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BestHoursHeader(stringResource(R.string.best_hours_subtitle_format, BestHours.WEEKS))
        AppCard(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = loading }) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                repeat(BestHours.MAX_WINDOWS) { AppPlaceholder(Modifier.fillMaxWidth().height(36.dp), contentDescription = null) }
            }
        }
        ByWeekdayRow(onOpenWeekday)
        Column(
            Modifier.padding(top = 12.dp).clearAndSetSemantics {},
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AppPlaceholderLine(0.40f, contentDescription = null)
            AppPlaceholderLine(0.85f, height = 20.dp, contentDescription = null)
            AppPlaceholderLine(0.60f, contentDescription = null)
            repeat(STORE_ROWS) { AppPlaceholder(Modifier.fillMaxWidth().height(40.dp), contentDescription = null) }
        }
    }
}

/** The tab shows the top three stores. */
private const val STORE_ROWS = 3
