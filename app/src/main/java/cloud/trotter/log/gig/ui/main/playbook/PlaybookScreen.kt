package cloud.trotter.log.gig.ui.main.playbook

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.CouldNotLoad
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.ui.components.HowNumbersWorkFooter
import cloud.trotter.log.gig.ui.components.RebuildingRecords
import cloud.trotter.log.gig.ui.components.UpdatingRecordsLine

/**
 * **Plan** (#1024 section C, reshaped by #1513) — the app's third destination: *Home = today · Recap = the past ·
 * Plan = the next move*.
 *
 * Top to bottom:
 *  1. **My best hours so far**: up to three windows of the last 12 weeks, best first, and the By weekday row, which
 *     opens each weekday's hours ([BestHoursWeekdayScreen]);
 *  2. **This week's plan**, with live progress: the visible half of the Sunday grading loop;
 *  3. **Where you earn**: the top three stores by profit and "See all stores" ([StoresScreen]);
 *  4. one **"How these numbers work"** disclosure.
 *
 * One tier: #1513 retired the hour-by-weekday heatmap and the More numbers switch with it.
 *
 * UDF: immutable state down, navigation lambdas up. No reads of its own (see [PlaybookViewModel]). The only ticking
 * value on the screen is the plan card's own hour boundary, derived at that composable (Reactive-UI rule 2).
 */
@Composable
fun PlaybookScreen(
    onOpenSettings: () -> Unit,
    onOpenPlan: () -> Unit,
    onOpenWeekday: () -> Unit,
    onOpenStores: () -> Unit,
    viewModel: PlaybookViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    PlaybookContent(
        uiState = uiState,
        onOpenSettings = onOpenSettings,
        onOpenPlan = onOpenPlan,
        onOpenWeekday = onOpenWeekday,
        onOpenStores = onOpenStores,
        onRetry = viewModel::retry,
    )
}

/**
 * The Plan tab's Scaffold (#1463 hoisted it out of [PlaybookScreen] so a screenshot test can render it without Hilt).
 * Stateless: state down, intents up.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybookContent(
    uiState: PlaybookUiState,
    onOpenSettings: () -> Unit,
    onOpenPlan: () -> Unit,
    onOpenWeekday: () -> Unit,
    onOpenStores: () -> Unit,
    onRetry: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                // A tab root (#1447): no back button; Settings is the gear.
                title = { Text(stringResource(R.string.playbook_screen_title)) },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.settings_home_title),
                        )
                    }
                },
            )
        },
    ) { padding ->
        // F1 (#1024 review): no block renders until the first read-model emission. Every block below has an honest
        // empty state, and on a cold open they would ALL be true for a frame; placeholders shaped like the blocks
        // show meanwhile.
        Column(Modifier.padding(padding).fillMaxSize()) {
            UpdatingRecordsLine(updating = uiState.records == RecordsStatus.UPDATING)
            when {
                uiState.failed -> CouldNotLoad(
                    what = stringResource(R.string.playbook_could_not_load_what),
                    onRetry = onRetry,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                uiState.loading -> PlaybookPlaceholder(onOpenWeekday)
                // The best hours, the plan grade and the store figures are all held back.
                uiState.records == RecordsStatus.REBUILDING -> RebuildingRecords(Modifier.padding(horizontal = 16.dp))
                else -> PlaybookCards(uiState, onOpenPlan, onOpenWeekday, onOpenStores)
            }
        }
    }
}

/** The loaded tab: best hours, the plan, the stores and the footer, in one scrolling column. */
@Composable
private fun ColumnScope.PlaybookCards(
    uiState: PlaybookUiState,
    onOpenPlan: () -> Unit,
    onOpenWeekday: () -> Unit,
    onOpenStores: () -> Unit,
) {
    Column(
        modifier = Modifier
            .weight(1f)
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .fillMaxWidth(),
    ) {
        BestHoursSection(list = uiState.bestHours, onOpenWeekday = onOpenWeekday)
        Spacer(Modifier.height(24.dp))

        PlanProgressCard(grade = uiState.planGrade, onOpenPlan = onOpenPlan)
        Spacer(Modifier.height(16.dp))

        // Declares the scope of the stores below it: the whole record, not a view of any period (#979).
        AllTimeBadge()
        Spacer(Modifier.height(12.dp))
        WhereYouEarnCard(cards = uiState.storeCards, onSeeAll = onOpenStores)
        Spacer(Modifier.height(16.dp))

        // #1024 part 3: the plan-projection line belongs on every screen that renders plan or best-hours rates.
        HowNumbersWorkFooter(
            includePlanProjection = true,
            extraNotes = listOf(stringResource(R.string.patterns_tab_stores_manual_note)),
        )
        Spacer(Modifier.height(24.dp))
    }
}
