package cloud.trotter.log.gig.ui.bubble

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cloud.trotter.log.gig.core.data.vehicle.Garage
import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.model.vehicle.DashVehicleStamp
import cloud.trotter.log.gig.domain.model.vehicle.DashVehicles
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpensePage
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpensePick
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSheet
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSheetModel
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSubcard
import cloud.trotter.log.gig.feature.bubble.hud.expense.hasLabel
import cloud.trotter.log.gig.feature.bubble.hud.vehicle.VehicleChip
import cloud.trotter.log.gig.feature.bubble.hud.vehicle.VehicleChipInput
import cloud.trotter.log.gig.feature.bubble.hud.vehicle.VehicleChipMapper
import cloud.trotter.log.gig.feature.bubble.hud.vehicle.VehicleChipModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/*
 * The expense entry (category tiles, then the keypad sheet) and its rules, shared by the bubble (`ExpenseHud`) and the
 * Spending screen (#1520). Each host holds its own `ExpenseEntryState` and `ExpenseActions`; the save, the undo and
 * the rules below have one owner here.
 */

/** The one expense owner rule: the shown shift's session, else none. */
internal fun entryOwner(region: PlatformRegion?): String? = region?.session?.sessionId

/**
 * The entry's vehicle chip for [region]: while its shift runs, the vehicle stamped on that shift, else the active one
 * ([VehicleChipMapper]).
 */
internal fun expenseVehicleChip(garage: Garage?, stamps: List<DashVehicleStamp>, region: PlatformRegion?): VehicleChipModel? {
    val stampedId = DashVehicles.perDash(stamps).firstOrNull { it.sessionId == region?.session?.sessionId }?.vehicleId
    val stamped = stampedId?.let { id -> garage?.takeIf { it.readable }?.vehicles?.firstOrNull { it.id == id } }
    return VehicleChipMapper.map(
        garage?.let { VehicleChipInput(it.active, stamped, region?.session != null, it.vehicles, it.readable) },
    )
}

/**
 * The entry's content: the tiles on [ExpensePage.SUBCARD], the keypad sheet on [ExpensePage.SHEET]. Log writes
 * through [actions] (`EXPENSE_LOGGED` or `FUEL_FILLUP`), owned by [owner]'s shift, with the chip's vehicle and the
 * GPS odometer at the tap.
 */
@Composable
internal fun ExpenseEntryContent(
    entry: ExpenseEntryState,
    actions: ExpenseActions,
    recentLabels: (ExpenseCategory) -> Flow<List<String>>,
    vehicleChip: StateFlow<VehicleChipModel?>,
    gpsTotalMiles: StateFlow<Double?>,
    owner: () -> String?,
    onAddVehicle: () -> Unit,
) {
    val busy by actions.busy.collectAsStateWithLifecycle()
    if (entry.page == ExpensePage.SUBCARD) {
        ExpenseSubcard { pick -> if (!busy) { actions.reopen(); entry.select(pick) } }
        return
    }
    val failure by actions.failed.collectAsStateWithLifecycle()
    val model by vehicleChip.collectAsStateWithLifecycle()
    var menuOpen by rememberSaveable(entry.entryId) { mutableStateOf(false) }
    val chip: (@Composable () -> Unit)? = if (entry.pick == ExpensePick.Fuel ||
        entry.pick == ExpensePick.Expense(ExpenseCategory.CAR_CARE)) {
        {
            model?.let {
                VehicleChip(it.forEntry(entry.vehicleId), menuOpen, { menuOpen = true },
                    { menuOpen = false }, onSelect = { id -> entry.vehicleId = id; menuOpen = false },
                    onAdd = { menuOpen = false; onAddVehicle() })
            }
        }
    } else null
    // Keep the GPS source subscribed while entering; read its current value at the tap.
    gpsTotalMiles.collectAsStateWithLifecycle()
    val category = (entry.pick as? ExpensePick.Expense)?.category
    val labels = remember(category, recentLabels) { category?.let(recentLabels) ?: flowOf(emptyList()) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    fun closeKeyboard() { entry.keyboardOpen = false; focus.clearFocus(); keyboard?.hide() }
    key(category) {
        val recent by labels.collectAsStateWithLifecycle(emptyList())
        Column(Modifier.fillMaxSize()) {
            ExpenseSheet(ExpenseSheetModel(entry.pick, entry.totalDigits, entry.gallonsDigits, entry.label,
                recent, entry.activeField, busy, failure, entry.keyboardOpen),
                onBack = { closeKeyboard(); entry.back() },
                onField = { closeKeyboard(); entry.activeField = it },
                onLabel = { entry.label = it }, onSelectLabel = { closeKeyboard(); entry.label = it }, onNewLabel = { entry.newLabel(recent) },
                onEditLabel = entry::editLabel,
                onKeyboardDone = ::closeKeyboard, onDigit = entry::digit, onPoint = entry::point,
                onBackspace = entry::backspace, vehicleChip = chip, onLog = {
                    closeKeyboard()
                    val vehicleId = vehicleChip.value?.forEntry(entry.vehicleId)?.activeId
                    when (val pick = entry.pick) {
                        ExpensePick.Fuel -> actions.logFuel(owner(), entry.totalCents, entry.gallonsDigits,
                            gpsTotalMiles.value, entry.entryId, vehicleId)
                        is ExpensePick.Expense -> actions.logExpense(owner(), pick.category, entry.totalCents,
                            entry.label.takeIf { pick.hasLabel }, entry.entryId, vehicleId)
                    }
                })
        }
    }
}
