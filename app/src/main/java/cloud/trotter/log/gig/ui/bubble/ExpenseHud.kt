package cloud.trotter.log.gig.ui.bubble

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.feature.bubble.hud.expense.*
import cloud.trotter.log.gig.feature.bubble.hud.undo.*
import kotlinx.coroutines.flow.map

@Stable
internal class ExpenseHud(private val viewModel: BubbleViewModel, private val entry: ExpenseEntryState,
    private val closeLog: () -> Unit, private val openVehicleAdd: () -> Unit) : SheetPort {
    override val key = EntrySheet.EXPENSE
    override val entryId get() = entry.entryId
    override val completed by lazy { viewModel.expenseActions.committed.map { it.entryId } }
    override fun completionHandled() = viewModel.expenseActions.committedHandled()
    override fun show() = openSubcard()

    override val open get() = entry.open
    override val compact get() = entry.page == ExpensePage.SUBCARD
    fun openSubcard() { closeLog(); viewModel.expenseActions.reopen(); entry.show() }
    override fun back() { entry.back() }
    override fun dismiss() { entry.open = false; entry.keyboardOpen = false }

    /** The shared entry ([ExpenseEntryContent]) over the bubble's shown shift. */
    @Composable
    fun Sheet() = ExpenseEntryContent(entry, viewModel.expenseActions, viewModel::recentLabels, viewModel.vehicleChip,
        viewModel.gpsTotalMiles, viewModel::expenseOwner, openVehicleAdd)

    @Composable
    fun UndoVisible(): Boolean {
        val commit by viewModel.expenseActions.undo.collectAsStateWithLifecycle()
        val visible = undoStripVisible(commit?.strip)
        if (!visible) commit?.let { SideEffect { viewModel.expenseActions.undoExpired(it) } }
        return visible
    }
    @Composable fun Cue(): Boolean = UndoVisible()
    @Composable
    override fun Band(): SheetBand? {
        val commit by viewModel.expenseActions.undo.collectAsStateWithLifecycle()
        val visible = UndoVisible()
        return commit?.takeIf { visible }?.let { model ->
            SheetBand(model.strip.token) { UndoStrip(model.strip) { viewModel.expenseActions.undo(model) } }
        }
    }
}

@Composable
internal fun rememberExpenseHud(viewModel: BubbleViewModel, closeLog: () -> Unit, openVehicleAdd: () -> Unit): ExpenseHud {
    val entry = rememberExpenseEntryState()
    val hud = remember(viewModel, entry, closeLog, openVehicleAdd) { ExpenseHud(viewModel, entry, closeLog, openVehicleAdd) }
    return hud
}
