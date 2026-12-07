package cloud.trotter.log.gig.ui.main.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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

/**
 * Home before the setup flag is read (#1448): grey blocks shaped like the header line, the Today card and the week
 * card. TalkBack reads the whole page once as "Loading".
 */
@Composable
internal fun HomePlaceholder(modifier: Modifier = Modifier) {
    LoadingGroup(modifier) {
        AppPlaceholderLine(0.5f, height = 24.dp, contentDescription = null)
        AppCard(Modifier.fillMaxWidth()) { TodayBlocks() }
        AppCard(Modifier.fillMaxWidth()) {
            AppPlaceholderLine(0.25f, contentDescription = null)
            Spacer(Modifier.height(8.dp))
            AppPlaceholder(Modifier.fillMaxWidth(0.5f).height(36.dp), contentDescription = null)
            Spacer(Modifier.height(8.dp))
            AppPlaceholderLine(0.6f, contentDescription = null)
        }
    }
}

/** The Today card before its reads answer (#1448): its figure over the four supporting figures. */
@Composable
internal fun TodayPlaceholder(modifier: Modifier = Modifier) {
    LoadingGroup(modifier) { AppCard(Modifier.fillMaxWidth()) { TodayBlocks() } }
}

/** A column of placeholders read once as "Loading". */
@Composable
private fun LoadingGroup(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val loading = stringResource(R.string.common_loading)
    Column(
        modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

@Composable
private fun TodayBlocks() {
    AppPlaceholderLine(0.2f, contentDescription = null)
    Spacer(Modifier.height(8.dp))
    AppPlaceholder(Modifier.fillMaxWidth(0.45f).height(40.dp), contentDescription = null)
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(SUPPORTING_FIGURES) {
            AppPlaceholder(Modifier.weight(1f).height(32.dp), contentDescription = null)
        }
    }
}

private const val SUPPORTING_FIGURES = 4
