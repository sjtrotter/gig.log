package cloud.trotter.log.gig.ui.main.analytics.spending

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.LedgerRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.core.data.vehicle.DashVehicleRepository
import cloud.trotter.log.gig.core.data.vehicle.Garage
import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.core.database.analytics.ExpenseRecordEntity
import cloud.trotter.log.gig.core.database.analytics.FuelRecordEntity
import cloud.trotter.log.gig.core.database.analytics.LedgerDao
import cloud.trotter.log.gig.core.state.StateManagerV2
import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.SpendingCategory
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.ExpenseLoggedPayload
import cloud.trotter.log.gig.domain.model.event.payload.FuelFillupPayload
import cloud.trotter.log.gig.domain.model.event.payload.LedgerEntryVoidedPayload
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseField
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpensePage
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpensePick
import cloud.trotter.log.gig.ui.main.navigation.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * #1520: Spending's ViewModel over a real [LedgerRepository] with a mocked event log and DAO. The rows sum to the total
 * with voided entries left out, and Log spending writes the same `EXPENSE_LOGGED` / `FUEL_FILLUP` events the bubble
 * does, through the bubble's `ExpenseActions`, with its Undo.
 *
 * **Harness note** (as `ShiftsViewModelTest`'s): the ViewModel reads the local-date flow, which sleeps until the next
 * local midnight forever, so settle with `runCurrent()`, never `advanceUntilIdle()`, and cancel the ViewModel's scope
 * before the body ends ([runWithViewModel] does it).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpendingViewModelTest {

    private val appEvents: AppEventRepo = mock()
    private val ledgerDao: LedgerDao = mock()
    private val ledger = LedgerRepository(appEvents, ledgerDao)
    private val recordsStatusRepository: RecordsStatusRepository = mock {
        on { status } doReturn MutableStateFlow(RecordsStatus.UP_TO_DATE)
    }
    private val stateManager: StateManagerV2 = mock { on { state } doReturn MutableStateFlow(AppState()) }
    private val garageRepository: GarageRepository = mock {
        on { garage } doReturn flowOf(Garage(emptyList(), null, readable = true))
    }
    private val dashVehicleRepository: DashVehicleRepository = mock { on { stamps } doReturn flowOf(emptyList()) }
    private val odometerRepository: OdometerRepository = mock { on { totalMilesFlow } doReturn flowOf(null) }
    private val clock: Clock = Clock.fixed(Instant.parse("2026-10-28T18:00:00Z"), ZoneOffset.UTC)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.runWithViewModel(week: String? = null, block: (SpendingViewModel) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val handle = SavedStateHandle(listOfNotNull(week?.let { Screen.Spending.ARG_WEEK to it }).toMap())
        val viewModel = SpendingViewModel(
            handle, ledger, recordsStatusRepository, stateManager, garageRepository, dashVehicleRepository,
            odometerRepository, clock,
        )
        val collector = launch { viewModel.uiState.collect {} }
        testScheduler.runCurrent()
        try {
            block(viewModel)
        } finally {
            collector.cancel()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `the rows sum to the total and voided entries are left out`() = runTest {
        whenever(ledgerDao.expensesBetween(any(), any())).thenReturn(
            flowOf(
                listOf(
                    ExpenseRecordEntity(1, null, 100, "FOOD", 18.30, null, voidedAt = null),
                    ExpenseRecordEntity(2, null, 100, "PARKING", 6.00, null, voidedAt = null),
                    ExpenseRecordEntity(3, null, 100, "PARKING", 40.00, null, voidedAt = 200),
                    ExpenseRecordEntity(4, "s", 100, "CAR_CARE", 10.00, "wipers", voidedAt = null),
                ),
            ),
        )
        whenever(ledgerDao.fuelBetween(any(), any())).thenReturn(
            flowOf(
                listOf(
                    FuelRecordEntity(5, null, 100, 52.10, 14.2, null, voidedAt = null),
                    FuelRecordEntity(6, null, 100, 30.00, 8.0, null, voidedAt = 200),
                ),
            ),
        )
        runWithViewModel { viewModel ->
            val state = viewModel.uiState.value
            assertTrue(state.loaded)
            assertEquals(
                listOf(SpendingCategory.GAS, SpendingCategory.CAR_CARE, SpendingCategory.PARKING, SpendingCategory.FOOD),
                state.spending.rows.map { it.category },
            )
            assertEquals(52.10, state.spending.rows.first().amount, 1e-9)
            assertEquals(14.2, state.spending.rows.first().gallons!!, 1e-9)
            assertEquals(6.00, state.spending.rows[2].amount, 1e-9)
            assertEquals(state.spending.rows.sumOf { it.amount }, state.spending.total, 0.0)
            assertEquals(86.40, state.spending.total, 1e-9)
        }
    }

    @Test
    fun `the week argument names the week shown`() = runTest {
        whenever(ledgerDao.expensesBetween(any(), any())).thenReturn(flowOf(emptyList()))
        whenever(ledgerDao.fuelBetween(any(), any())).thenReturn(flowOf(emptyList()))
        runWithViewModel(week = "2026-10-26") { viewModel ->
            val state = viewModel.uiState.value
            assertEquals(LocalDate.of(2026, 10, 26), state.week.startDate)
            assertTrue(state.spending.rows.isEmpty())
        }
    }

    @Test
    fun `Log spending writes the bubble's EXPENSE_LOGGED and FUEL_FILLUP events and arms its Undo`() = runTest {
        whenever(ledgerDao.expensesBetween(any(), any())).thenReturn(flowOf(emptyList()))
        whenever(ledgerDao.fuelBetween(any(), any())).thenReturn(flowOf(emptyList()))
        whenever(appEvents.appendUserEvent(any(), isNull())).thenReturn(41L, 42L, 43L)
        runWithViewModel { viewModel ->
            val actions = viewModel.expenseActions
            actions.logExpense(viewModel.expenseOwner(), ExpenseCategory.PARKING, 600, null, entryId = 1)
            testScheduler.runCurrent()
            actions.logFuel(viewModel.expenseOwner(), 4210, "11.125", null, entryId = 2)
            testScheduler.runCurrent()

            val commit = actions.undo.value
            assertNotNull(commit)
            assertEquals(42L, commit!!.strip.committedSequenceId)
            actions.undo(commit)
            testScheduler.runCurrent()
        }

        val captor = argumentCaptor<AppEvent>()
        verify(appEvents, times(3)).appendUserEvent(captor.capture(), isNull())
        assertEquals(
            listOf(AppEventType.EXPENSE_LOGGED, AppEventType.FUEL_FILLUP, AppEventType.LEDGER_ENTRY_VOIDED),
            captor.allValues.map { it.type },
        )
        assertEquals(ExpenseLoggedPayload(null, ExpenseCategory.PARKING, 6.0, null), captor.allValues[0].payload)
        assertEquals(FuelFillupPayload(null, 42.10, 11.125, null), captor.allValues[1].payload)
        assertEquals(LedgerEntryVoidedPayload(42L), captor.allValues[2].payload)
    }

    @Test
    fun `an entry left for Add vehicle reopens on its draft`() = runTest {
        whenever(ledgerDao.expensesBetween(any(), any())).thenReturn(flowOf(emptyList()))
        whenever(ledgerDao.fuelBetween(any(), any())).thenReturn(flowOf(emptyList()))
        runWithViewModel { viewModel ->
            val entry = viewModel.entry
            // The first showing has nothing to resume.
            viewModel.resumeEntry()
            assertFalse(entry.open)

            viewModel.openEntry()
            entry.select(ExpensePick.Fuel)
            listOf(4, 2, 1).forEach(entry::digit)
            entry.activeField = ExpenseField.GALLONS
            listOf(1, 1).forEach(entry::digit)
            entry.vehicleId = "car-2"
            val entryId = entry.entryId

            viewModel.leaveEntryForVehicleAdd()
            assertFalse(entry.open)
            viewModel.resumeEntry()

            assertTrue(entry.open)
            assertEquals(ExpensePage.SHEET, entry.page)
            assertEquals(ExpensePick.Fuel, entry.pick)
            assertEquals("421", entry.totalDigits)
            assertEquals("11", entry.gallonsDigits)
            assertEquals("car-2", entry.vehicleId)
            assertEquals(entryId, entry.entryId)

            // Resumed once: a later showing leaves a closed sheet closed.
            entry.open = false
            viewModel.resumeEntry()
            assertFalse(entry.open)
        }
    }
}
