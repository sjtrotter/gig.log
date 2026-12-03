package cloud.trotter.log.gig.ui.main.analytics.spending

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholder
import cloud.trotter.log.gig.core.designsystem.component.AppPlaceholderLine
import cloud.trotter.log.gig.core.designsystem.component.CouldNotLoad
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.SpendingCategory
import cloud.trotter.log.gig.domain.analytics.SpendingRow
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpensePick
import cloud.trotter.log.gig.feature.bubble.hud.expense.labelResource
import cloud.trotter.log.gig.feature.bubble.hud.undo.UndoStrip
import cloud.trotter.log.gig.feature.bubble.hud.undo.UndoStripModel
import cloud.trotter.log.gig.feature.bubble.hud.undo.undoStripVisible
import cloud.trotter.log.gig.ui.bubble.ExpenseEntryContent
import cloud.trotter.log.gig.ui.bubble.rememberExpenseEntryState
import cloud.trotter.log.gig.ui.components.HairlineDivider
import cloud.trotter.log.gig.ui.components.RebuildingRecords
import cloud.trotter.log.gig.ui.components.UpdatingRecordsLine
import cloud.trotter.log.gig.ui.main.analytics.weekTitle

/**
 * Spending (#1520): the week's logged purchases, opened from Recap's Spending row at Recap's week. Title bar with
 * Back; the week in words, no arrows; "Logged this week" and the total; one row per category in a fixed order, Gas
 * first with its gallons, a category with nothing logged left out. Never beside Profit: gas is already priced into
 * Profit through cost per mile. **Log spending** opens the bubble's expense entry (its tiles and keypad sheet) in a
 * bottom sheet, with the bubble's save path; Undo shows at the bottom while its window runs. No ticker: the figures are
 * the ledger's, re-emitting on each write.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpendingScreen(
    onBack: () -> Unit,
    onAddVehicle: () -> Unit,
    viewModel: SpendingViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val entry = rememberExpenseEntryState()
    val actions = viewModel.expenseActions
    // A logged entry closes its sheet, as the bubble's host does; the Undo strip stays on the screen.
    LaunchedEffect(actions, entry) {
        actions.committed.collect { done ->
            if (entry.open && entry.entryId == done.entryId) {
                entry.open = false
                entry.keyboardOpen = false
            }
            actions.committedHandled()
        }
    }
    val commit by actions.undo.collectAsStateWithLifecycle()
    val undoVisible = undoStripVisible(commit?.strip)
    if (!undoVisible) commit?.let { SideEffect { actions.undoExpired(it) } }

    SpendingContent(
        uiState = uiState,
        onBack = onBack,
        onRetry = viewModel::retry,
        onLog = {
            actions.reopen()
            entry.show()
        },
        undo = commit?.takeIf { undoVisible }?.strip,
        onUndo = { commit?.let { actions.undo(it) } },
    )

    if (entry.open) {
        ModalBottomSheet(
            onDismissRequest = {
                entry.open = false
                entry.keyboardOpen = false
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            ExpenseEntryContent(
                entry, actions, viewModel::recentLabels, viewModel.vehicleChip, viewModel.gpsTotalMiles,
                viewModel::expenseOwner,
                onAddVehicle = {
                    entry.open = false
                    onAddVehicle()
                },
            )
        }
    }
}

/** Spending's Scaffold, stateless: tests and screenshots compose this. [undo] is the Undo strip's model while it shows. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SpendingContent(
    uiState: SpendingUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onLog: () -> Unit,
    undo: UndoStripModel? = null,
    onUndo: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.spending_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_content_desc_back))
                    }
                },
            )
        },
        bottomBar = {
            if (undo != null) Box(Modifier.navigationBarsPadding().padding(horizontal = 16.dp)) { UndoStrip(undo, onUndo) }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            UpdatingRecordsLine(updating = uiState.records == RecordsStatus.UPDATING && !uiState.failed)
            if (uiState.failed) {
                CouldNotLoad(
                    what = stringResource(R.string.spending_could_not_load_what),
                    onRetry = onRetry,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            } else {
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    SpendingBody(uiState, onLog)
                }
            }
        }
    }
}

/** The week's name, then its figures or the state that holds them back; Log spending in every one. */
@Composable
private fun SpendingBody(uiState: SpendingUiState, onLog: () -> Unit) {
    val c = AppTheme.colors
    if (uiState.loaded) {
        Text(weekTitle(uiState.week, uiState.today), style = MaterialTheme.typography.titleMedium, color = c.text)
    }
    when {
        // Words and controls that need no records show at once; every figure is a grey block, never $0.00.
        !uiState.loaded -> SpendingPlaceholder(uiState.thisWeek)
        uiState.records == RecordsStatus.REBUILDING -> RebuildingRecords()
        uiState.spending.rows.isEmpty() -> Text(
            stringResource(if (uiState.thisWeek) R.string.spending_none_this_week else R.string.spending_none),
            style = MaterialTheme.typography.titleMedium,
            color = c.text,
        )
        else -> {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                LoggedLabel(uiState.thisWeek)
                Text(Formats.money(uiState.spending.total), style = AppTheme.num.heroNum, color = c.text)
            }
            AppCard(Modifier.fillMaxWidth()) {
                uiState.spending.rows.forEachIndexed { index, row ->
                    if (index > 0) HairlineDivider()
                    SpendingRowLine(row)
                }
            }
        }
    }
    Button(onClick = onLog, modifier = Modifier.testTag(SPENDING_LOG_TAG)) { Text(stringResource(R.string.spending_log)) }
}

@Composable
private fun LoggedLabel(thisWeek: Boolean) {
    Text(
        stringResource(if (thisWeek) R.string.spending_logged_this_week else R.string.spending_logged),
        style = MaterialTheme.typography.labelMedium,
        color = AppTheme.colors.text2,
    )
}

/** "Gas, 14.2 gal  $52.10", "Car care  $10.00": the bubble's tile names. */
@Composable
private fun SpendingRowLine(row: SpendingRow) {
    val name = stringResource(row.category.pick.labelResource)
    val label = row.gallons?.let { stringResource(R.string.spending_gas_gallons_format, name, Formats.decimal(it)) } ?: name
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("spending-row-${row.category.name}")) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = AppTheme.colors.text)
        Text(
            Formats.money(row.amount),
            Modifier.padding(start = 12.dp),
            style = AppTheme.num.smNum,
            color = AppTheme.colors.text,
        )
    }
}

/** The label, then grey blocks shaped like the total and four rows. TalkBack reads the blocks once as "Loading". */
@Composable
private fun SpendingPlaceholder(thisWeek: Boolean) {
    val loading = stringResource(R.string.common_loading)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LoggedLabel(thisWeek)
        AppPlaceholder(Modifier.fillMaxWidth(0.4f).height(40.dp), contentDescription = null)
    }
    AppCard(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = loading }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PLACEHOLDER_LINES.forEach { AppPlaceholderLine(it, contentDescription = null) }
        }
    }
}

/** The bubble's tile for a row, whose name the row reuses. */
private val SpendingCategory.pick: ExpensePick
    get() = when (this) {
        SpendingCategory.GAS -> ExpensePick.Fuel
        SpendingCategory.CAR_CARE -> ExpensePick.Expense(ExpenseCategory.CAR_CARE)
        SpendingCategory.PARKING -> ExpensePick.Expense(ExpenseCategory.PARKING)
        SpendingCategory.FOOD -> ExpensePick.Expense(ExpenseCategory.FOOD)
        SpendingCategory.SUPPLIES -> ExpensePick.Expense(ExpenseCategory.SUPPLIES)
        SpendingCategory.OTHER -> ExpensePick.Expense(ExpenseCategory.OTHER)
    }

private val PLACEHOLDER_LINES = listOf(0.70f, 0.55f, 0.82f, 0.48f)

/** The Log spending button's test tag. */
internal const val SPENDING_LOG_TAG = "spending-log"
