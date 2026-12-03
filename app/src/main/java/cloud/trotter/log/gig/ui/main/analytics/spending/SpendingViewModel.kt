package cloud.trotter.log.gig.ui.main.analytics.spending

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.LedgerRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.analytics.currentLocalDateFlow
import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.core.data.vehicle.DashVehicleRepository
import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.core.state.StateManagerV2
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindow
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindows
import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.analytics.PeriodSpending
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.WindowGranularity
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.focusedPlatform
import cloud.trotter.log.gig.feature.bubble.hud.vehicle.VehicleChipModel
import cloud.trotter.log.gig.ui.bubble.ExpenseActions
import cloud.trotter.log.gig.ui.bubble.ExpenseEntryState
import cloud.trotter.log.gig.ui.bubble.entryOwner
import cloud.trotter.log.gig.ui.bubble.expenseVehicleChip
import cloud.trotter.log.gig.ui.main.navigation.Screen
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import timber.log.Timber
import java.time.Clock
import java.time.LocalDate
import java.time.format.DateTimeParseException
import javax.inject.Inject

/** Spending's state (#1520): one Monday week's logged spending by category. */
data class SpendingUiState(
    /** False until the first read emits. */
    val loaded: Boolean = true,
    val failed: Boolean = false,
    val records: RecordsStatus = RecordsStatus.UP_TO_DATE,
    /** The device's local date: the anchor of "this week" in the week's name. */
    val today: LocalDate = LocalDate.now(),
    val week: AnalyticsWindow = AnalyticsWindows.current(WindowGranularity.WEEK, today),
    /** Its rows, Gas first; the total is their sum, the figure Recap's Spending row shows. */
    val spending: PeriodSpending = PeriodSpending.EMPTY,
) {
    /** True when [week] holds today: "Logged this week", "Nothing logged this week". */
    val thisWeek: Boolean get() = week.contains(today)
}

/**
 * State holder for Spending, opened from Recap's Spending row at Recap's week (the route's ISO `week` argument; absent
 * or unparsable, this week). The rows are [LedgerRepository.spendingSummary], whose total Recap's row reads through
 * [LedgerRepository.spending]: one read, one sum (Principle 5). Follows the shared states: loading, updating,
 * rebuilding, couldn't load.
 *
 * **Log spending** opens the bubble's expense entry (`ExpenseEntryContent`): [expenseActions] is the same save path
 * and undo the bubble uses (`EXPENSE_LOGGED` or `FUEL_FILLUP` through [LedgerRepository]), the owner and the vehicle
 * chip follow the focused app's shift through the same rules ([entryOwner], [expenseVehicleChip]). An entry is
 * logged now, so it lands in this week whatever week the screen shows.
 *
 * Privacy: amounts, categories and gallons only; a label the dasher types goes to the ledger, never to this state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SpendingViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val ledgerRepository: LedgerRepository,
    private val recordsStatusRepository: RecordsStatusRepository,
    stateManager: StateManagerV2,
    garageRepository: GarageRepository,
    dashVehicleRepository: DashVehicleRepository,
    odometerRepository: OdometerRepository,
    clock: Clock,
) : ViewModel() {

    /** The Monday the route names, or null for this week. */
    private val weekArg: LocalDate? = savedStateHandle.get<String>(Screen.Spending.ARG_WEEK)?.let {
        try {
            LocalDate.parse(it)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private val attempts = MutableStateFlow(0)

    /** UDF intent: the failure pattern's Retry. */
    fun retry() {
        attempts.value++
    }

    val uiState: StateFlow<SpendingUiState> = attempts.flatMapLatest { attempt ->
        currentLocalDateFlow()
            .map { today -> today to AnalyticsWindows.current(WindowGranularity.WEEK, weekArg ?: today) }
            .distinctUntilChanged()
            .flatMapLatest { (today, week) ->
                ledgerRepository.spendingSummary(week).map { SpendingUiState(today = today, week = week, spending = it) }
            }
            .onStart { if (attempt > 0) emit(SpendingUiState(loaded = false)) }
            .catch { e -> emit(failedRead(e)) }
            // The records status joins after the reads' catch, so a failed read keeps the real status.
            .combine(recordsStatusRepository.status) { state, records -> state.copy(records = records) }
            .catch { e -> emit(failedRead(e)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SpendingUiState(loaded = false))

    private fun failedRead(e: Throwable): SpendingUiState {
        if (e is CancellationException) throw e
        // P7: the failure class only, never record contents.
        Timber.tag(TAG).w(e, "spending read failed")
        return SpendingUiState(failed = true)
    }

    // ── The expense entry (the bubble's, reused) ──────────────────────────

    /** The bubble's save path and undo: each write appends one ledger event and arms Undo. */
    internal val expenseActions = ExpenseActions(viewModelScope, ledgerRepository, clock)

    /**
     * The entry's draft and page, held here rather than in the screen's composition so the Garage's Add vehicle round
     * trip keeps it: [leaveEntryForVehicleAdd] closes the sheet on the way out and [resumeEntry] reopens it on return.
     */
    internal val entry = ExpenseEntryState()

    /** True while Add vehicle is open over an entry that was open. */
    private var entryAwaitsReturn = false

    /** UDF intent: Log spending, a fresh entry on its tiles. */
    internal fun openEntry() {
        expenseActions.reopen()
        entry.show()
    }

    /** UDF intent: the vehicle chip's Add vehicle. The draft stays; only the sheet closes while the Garage shows. */
    internal fun leaveEntryForVehicleAdd() {
        if (!entry.open) return
        entryAwaitsReturn = true
        entry.open = false
        entry.keyboardOpen = false
    }

    /** UDF intent: the screen is shown again. An entry left for Add vehicle reopens on its draft. */
    internal fun resumeEntry() {
        if (!entryAwaitsReturn) return
        entryAwaitsReturn = false
        entry.open = true
    }

    /** The focused app's region, as the state machine reports it. */
    private val region: StateFlow<PlatformRegion?> = stateManager.state
        .map { state -> state.focusedPlatform()?.let { state.regions.platforms[it] } }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    internal val vehicleChip: StateFlow<VehicleChipModel?> =
        combine(garageRepository.garage, dashVehicleRepository.stamps, region) { g, s, r -> expenseVehicleChip(g, s, r) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    internal val gpsTotalMiles: StateFlow<Double?> =
        odometerRepository.totalMilesFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    internal fun recentLabels(category: ExpenseCategory): Flow<List<String>> = ledgerRepository.recentLabels(category)

    /** The running shift an entry belongs to, else none: the bubble's rule. */
    internal fun expenseOwner(): String? = entryOwner(region.value)

    private companion object {
        const val TAG = "SpendingVm"
    }
}
