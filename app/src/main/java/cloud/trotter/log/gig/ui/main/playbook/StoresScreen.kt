package cloud.trotter.log.gig.ui.main.playbook

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholder
import cloud.trotter.log.gig.core.designsystem.component.AppSegmented
import cloud.trotter.log.gig.core.designsystem.component.CouldNotLoad
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.ui.components.PatternsModel
import cloud.trotter.log.gig.ui.components.PatternsModel.LeaderboardSort
import cloud.trotter.log.gig.ui.components.RebuildingRecords
import cloud.trotter.log.gig.ui.components.UpdatingRecordsLine

/**
 * Stores (#1513), opened from the Plan tab's "See all stores": every store on record, lifetime, with the sort chips
 * (Profit/delivery / By wait / Recent). The same rows and detail sheet as the tab's top three ([StoreLeaderboard]).
 * Under the profit sort the ranked stores come first and the stores below the minimum follow without a rank, the
 * minimum said once above the rows (#1484). Above the rows, under every sort, the figure column says what it is
 * (Profit/delivery). Title bar with Back; the shared states.
 */
@Composable
fun StoresScreen(onBack: () -> Unit, viewModel: StoresViewModel = hiltViewModel()) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    StoresContent(uiState = uiState, onBack = onBack, onRetry = viewModel::retry)
}

/** The Stores Scaffold, stateless: tests and screenshots compose this. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StoresContent(uiState: StoresUiState, onBack: () -> Unit, onRetry: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.stores_title)) },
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when {
                    uiState.failed -> CouldNotLoad(what = stringResource(R.string.stores_could_not_load_what), onRetry = onRetry)
                    uiState.loading -> StoresPlaceholder()
                    uiState.records == RecordsStatus.REBUILDING -> RebuildingRecords()
                    else -> StoresList(uiState)
                }
            }
        }
    }
}

/** The all-time badge, then the sort chips over every store's row. */
@Composable
private fun StoresList(uiState: StoresUiState) {
    val c = AppTheme.colors
    var sort by rememberSaveable { mutableStateOf(LeaderboardSort.PROFIT_PER_DELIVERY) }
    AllTimeBadge()
    AppCard(Modifier.fillMaxWidth()) {
        if (uiState.cards.isEmpty()) {
            Text(
                text = stringResource(R.string.patterns_tab_no_stores),
                style = MaterialTheme.typography.bodyMedium,
                color = c.neutral,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        } else {
            val options = leaderboardSortOptions()
            AppSegmented(
                options = options.map { it.label },
                selected = options.first { it.sort == sort }.label,
                onSelect = { label -> options.firstOrNull { it.label == label }?.let { sort = it.sort } },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            StoresListHeader(showMinimum = sort == LeaderboardSort.PROFIT_PER_DELIVERY)
            Spacer(Modifier.height(10.dp))
            StoreLeaderboard(uiState.cards, PatternsModel.leaderboard(uiState.cards, sort))
        }
    }
}

/** Grey blocks shaped like the badge, the chips and five rows. TalkBack reads them once as "Loading". */
@Composable
private fun StoresPlaceholder() {
    val loading = stringResource(R.string.common_loading)
    Column(
        Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppPlaceholder(Modifier.fillMaxWidth(0.25f).height(24.dp), contentDescription = null)
        AppPlaceholder(Modifier.fillMaxWidth().height(36.dp), contentDescription = null)
        repeat(PLACEHOLDER_ROWS) { AppPlaceholder(Modifier.fillMaxWidth().height(40.dp), contentDescription = null) }
    }
}

private const val PLACEHOLDER_ROWS = 5
