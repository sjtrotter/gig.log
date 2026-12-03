package cloud.trotter.log.gig.ui.main.playbook

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmap
import cloud.trotter.log.gig.domain.analytics.HourOfWeekSamples
import cloud.trotter.log.gig.domain.analytics.HourReading
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.SampledDay
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanSchedule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate

/**
 * #1513: the By weekday ViewModel. It opens on the top window's weekday, keeps the weekday picked, and follows the
 * shared states (loading, rebuilding, couldn't load and Retry). Settles with `runCurrent()`: the local-date flow is an
 * unbounded virtual-time loop (the [PlaybookViewModelTest] harness).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BestHoursWeekdayViewModelTest {

    private val analyticsRepository: AnalyticsRepository = mock()
    private val recordsStatus = MutableStateFlow(RecordsStatus.UP_TO_DATE)
    private val recordsStatusRepository: RecordsStatusRepository = mock { on { status } doReturn recordsStatus }

    private val thisWeek: LocalDate = WeeklyPlanSchedule.weekStartOf(LocalDate.now())

    /** Friday 5 to 8 PM on three Fridays before this week; the 8 PM hour on two of them. */
    private val samples = HourOfWeekSamples(
        (3L downTo 1L).map { weeksBack ->
            SampledDay(
                date = thisWeek.minusWeeks(weeksBack).plusDays(4),
                dayIndex = 4,
                coverageHours = List(EarningsHeatmap.HOURS) { h -> if (h in 17..19 || (h == 20 && weeksBack < 3)) 1.0 else 0.0 },
                netDollars = List(EarningsHeatmap.HOURS) { h -> if (h in 17..19 || (h == 20 && weeksBack < 3)) 24.0 else 0.0 },
            )
        },
    )

    @Before
    fun setUp() {
        whenever(analyticsRepository.hourOfWeekSamples(any())).thenAnswer { MutableStateFlow(samples) }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.runWithViewModel(
        handle: SavedStateHandle = SavedStateHandle(),
        body: (BestHoursWeekdayViewModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = BestHoursWeekdayViewModel(handle, analyticsRepository, recordsStatusRepository)
        val collector = launch { viewModel.uiState.collect { } }
        testScheduler.runCurrent()
        try {
            body(viewModel)
        } finally {
            collector.cancel()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `before the first read the screen is loading`() {
        assertTrue(BestHoursWeekdayUiState().loading)
    }

    @Test
    fun `it opens on the top window's weekday with that weekday's rows`() = runTest {
        runWithViewModel { viewModel ->
            val state = viewModel.uiState.value
            assertFalse(state.loading)
            assertEquals(4, state.dayIndex)
            val day = requireNotNull(state.day)
            assertEquals(listOf(17, 18, 19, 20), day.rows.map { it.hour })
            assertEquals(HourReading.Ranked(24.0, 3), day.rows.first().reading)
            assertEquals(HourReading.MoreDaysNeeded(2), day.rows.last().reading)
            assertEquals(17 to 20, day.bestWindow?.let { it.startHour to it.endHourExclusive })
        }
    }

    @Test
    fun `a picked weekday is kept, and a weekday not worked has no rows`() = runTest {
        val handle = SavedStateHandle()
        runWithViewModel(handle) { viewModel ->
            viewModel.selectDay(0)
            testScheduler.runCurrent()
            assertEquals(0, viewModel.uiState.value.dayIndex)
            assertEquals(0, viewModel.uiState.value.day?.daysWorked)
            assertTrue(viewModel.uiState.value.day?.rows.orEmpty().isEmpty())
        }
        // The pick survives the ViewModel: it lives in the SavedStateHandle.
        runWithViewModel(handle) { viewModel -> assertEquals(0, viewModel.uiState.value.dayIndex) }
    }

    @Test
    fun `the records status rides the state`() = runTest {
        runWithViewModel { viewModel ->
            recordsStatus.value = RecordsStatus.REBUILDING
            testScheduler.runCurrent()
            assertEquals(RecordsStatus.REBUILDING, viewModel.uiState.value.records)
        }
    }

    @Test
    fun `a failed read becomes the failed state and retry reads again`() = runTest {
        var reads = 0
        whenever(analyticsRepository.hourOfWeekSamples(any())).thenAnswer {
            reads++
            if (reads == 1) flow<HourOfWeekSamples> { error("read failed") } else MutableStateFlow(samples)
        }
        runWithViewModel { viewModel ->
            assertTrue(viewModel.uiState.value.failed)
            viewModel.retry()
            testScheduler.runCurrent()
            assertFalse(viewModel.uiState.value.failed)
            assertFalse(viewModel.uiState.value.loading)
            assertEquals(2, reads)
        }
    }
}
