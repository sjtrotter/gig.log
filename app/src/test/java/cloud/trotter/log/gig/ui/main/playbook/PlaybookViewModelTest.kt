package cloud.trotter.log.gig.ui.main.playbook

import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.analytics.WeeklyPlanRepository
import cloud.trotter.log.gig.domain.analytics.BestHoursList
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmap
import cloud.trotter.log.gig.domain.analytics.HourOfWeekSamples
import cloud.trotter.log.gig.domain.analytics.PlanTarget
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.SampledDay
import cloud.trotter.log.gig.domain.analytics.SavedPlanWindow
import cloud.trotter.log.gig.domain.analytics.SavedWeeklyPlan
import cloud.trotter.log.gig.domain.analytics.StoreReportCard
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanSchedule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate

/**
 * #1024 section C, #1513 — the Plan tab's ViewModel: it grades **this** week's saved plan against the record, ranks the
 * best hours of the last 12 weeks from the same samples, and carries the stores.
 *
 * **Harness note — the midnight re-anchor is an unbounded virtual-time loop** (the documented
 * `WeeklyPlanViewModelTest` / `AnalyticsViewModelTest` pattern): settle with `runCurrent()`, never
 * `advanceUntilIdle()`, and cancel the ViewModel's scope inside the test body.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybookViewModelTest {

    private val analyticsRepository: AnalyticsRepository = mock()
    private val weeklyPlanRepository: WeeklyPlanRepository = mock()
    private val recordsStatus = MutableStateFlow(RecordsStatus.UP_TO_DATE)
    private val recordsStatusRepository: RecordsStatusRepository = mock { on { status } doReturn recordsStatus }

    private val savedPlans = MutableStateFlow<List<SavedWeeklyPlan>>(emptyList())

    /** This week's Monday — the week the driver is IN, which is the plan the Playbook shows. */
    private val thisWeek: LocalDate = WeeklyPlanSchedule.weekStartOf(LocalDate.now())

    /** A Monday 9–11am window worked in full: 2h online, $40 kept. */
    private fun mondayNineToEleven(date: LocalDate) = SampledDay(
        date = date,
        dayIndex = 0,
        coverageHours = MutableList(EarningsHeatmap.HOURS) { 0.0 }.also { it[9] = 1.0; it[10] = 1.0 },
        netDollars = MutableList(EarningsHeatmap.HOURS) { 0.0 }.also { it[9] = 25.0; it[10] = 15.0 },
    )

    /** This week's Monday worked 9 to 11 AM. */
    private val samplesFlow = MutableStateFlow(HourOfWeekSamples(listOf(mondayNineToEleven(thisWeek))))

    private fun planFor(weekStart: LocalDate) = SavedWeeklyPlan(
        weekStart = weekStart,
        savedAtMillis = 0L,
        target = PlanTarget.Hours(2),
        windows = listOf(SavedPlanWindow(0, 9, 11, 25.0, 5)),
        projectedKept = 50.0,
        randomKept = null,
    )

    @Before
    fun setUp() {
        whenever(analyticsRepository.hourOfWeekSamples(any())).thenAnswer { samplesFlow }
        whenever(analyticsRepository.storeReportCards()).thenAnswer { flowOf(emptyList<StoreReportCard>()) }
        whenever(weeklyPlanRepository.savedPlans).thenReturn(savedPlans)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.runWithViewModel(body: (PlaybookViewModel) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = PlaybookViewModel(analyticsRepository, weeklyPlanRepository, recordsStatusRepository)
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
    fun `the records status rides the Playbook state`() = runTest {
        runWithViewModel { viewModel ->
            assertEquals(RecordsStatus.UP_TO_DATE, viewModel.uiState.value.records)
            recordsStatus.value = RecordsStatus.REBUILDING
            testScheduler.runCurrent()
            assertEquals(RecordsStatus.REBUILDING, viewModel.uiState.value.records)
        }
    }

    @Test
    fun `a failed read becomes the failed state and retry reads again`() = runTest {
        var reads = 0
        whenever(analyticsRepository.storeReportCards()).thenAnswer {
            reads++
            if (reads == 1) flow<List<StoreReportCard>> { error("read failed") } else flowOf(emptyList())
        }
        runWithViewModel { viewModel ->
            assertTrue(viewModel.uiState.value.failed)
            assertFalse(viewModel.uiState.value.loading)
            viewModel.retry()
            testScheduler.runCurrent()
            assertFalse(viewModel.uiState.value.failed)
            assertFalse(viewModel.uiState.value.loading)
            assertEquals(2, reads)
        }
    }

    @Test
    fun `this week's saved plan is graded against the record`() = runTest {
        savedPlans.value = listOf(planFor(thisWeek))

        runWithViewModel { viewModel ->
            val state = viewModel.uiState.value
            assertFalse(state.loading)
            val grade = requireNotNull(state.planGrade)
            // The week the card labels itself with has ONE owner: the plan's own frozen weekStart.
            assertEquals(thisWeek, grade.weekStart)
            assertEquals(2, grade.plannedHours)
            assertEquals(2.0, grade.actualHours, 1e-9)
            assertEquals(40.0, grade.actualKept, 1e-9)
            assertEquals(50.0, grade.projectedKept, 1e-9)
        }
    }

    @Test
    fun `no plan for this week means no grade, never a fabricated one`() = runTest {
        // A plan exists — for a DIFFERENT week. The Playbook shows the week being worked, so this one
        // must not be picked up and graded as if it were this week's commitment.
        savedPlans.value = listOf(planFor(thisWeek.minusWeeks(1)))

        runWithViewModel { viewModel ->
            assertNull(viewModel.uiState.value.planGrade)
        }
    }

    /**
     * F3 (#1024 review). `WeeklyPlanCodec.decode` drops structurally-impossible windows with
     * `mapNotNull` but keeps the plan row, so a corrupt/older blob can decode to a window-less plan
     * that still carries a `projectedKept`. Rendering it produces "Not started yet — 0 hours
     * scheduled, $280 projected" forever.
     */
    @Test
    fun `a decoded plan with no windows is treated as no plan at all`() = runTest {
        savedPlans.value = listOf(planFor(thisWeek).copy(windows = emptyList()))

        runWithViewModel { viewModel ->
            assertNull(viewModel.uiState.value.planGrade)
        }
    }

    @Test
    fun `the stores ride through untouched`() = runTest {
        whenever(analyticsRepository.storeReportCards()).thenAnswer { flowOf(listOf(storeReportCard("Wendys"))) }

        runWithViewModel { viewModel ->
            assertEquals("Wendys", viewModel.uiState.value.storeCards.single().chainDisplay)
        }
    }

    @Test
    fun `one Monday worked is not enough yet, and three Mondays rank`() = runTest {
        runWithViewModel { viewModel ->
            // This week's Monday, 9 to 11 AM: one day of the three a window needs.
            val notYet = viewModel.uiState.value.bestHours as BestHoursList.NotEnoughYet
            assertEquals(1, notYet.candidates.single().days)

            samplesFlow.value = HourOfWeekSamples((2L downTo 0L).map { mondayNineToEleven(thisWeek.minusWeeks(it)) })
            testScheduler.runCurrent()
            val window = (viewModel.uiState.value.bestHours as BestHoursList.Ranked).windows.single()
            assertEquals(0 to (9 to 11), window.dayIndex to (window.startHour to window.endHourExclusive))
            assertEquals(3, window.days)
            // The median of the hour bars: 9 AM $25, 10 AM $15.
            assertEquals(20.0, window.dollarsPerHour, 1e-9)
        }
    }

    @Test
    fun `no time in the last 12 weeks is no shifts yet, though older shifts exist`() = runTest {
        samplesFlow.value = HourOfWeekSamples(listOf(mondayNineToEleven(thisWeek.minusWeeks(12))))
        runWithViewModel { viewModel ->
            assertEquals(BestHoursList.NoShifts, viewModel.uiState.value.bestHours)
        }
    }

    private fun storeReportCard(chainDisplay: String) = StoreReportCard(
        storeKey = "doordash|${chainDisplay.lowercase()}|02426",
        platform = "doordash",
        normalizedChain = chainDisplay.lowercase(),
        chainDisplay = chainDisplay,
        runningKey = "02426",
        address = "123 Main St",
        locationKnown = true,
        pickups = 4,
        deliveries = 6,
        gross = 88.0,
        net = 61.0,
        avgDwellMillis = 300_000.0,
        p50DwellMillis = 280_000L,
        p95DwellMillis = 540_000L,
        firstSeenAt = 1_700_000_000_000L,
        lastSeenAt = 1_700_100_000_000L,
    )
}
